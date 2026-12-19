package dev.trechos

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.trechos.predict.MemoryUserStore
import dev.trechos.predict.Predictor
import dev.trechos.predict.UserStore
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Teclado com dois modos:
 *  - QWERTY no padrão Samsung (símbolo no canto, popup de acentos, prévia da tecla);
 *  - grade 3x3 de trechos previstos (tokens).
 * Barra de cima: área de transferência, palavras sugeridas (ou o chip "Colar") e menu ⋯.
 * O modo escolhido fica salvo e volta igual na próxima vez que o teclado abrir.
 */
class TrechosKeyboardService : InputMethodService() {

    /**
     * QWERTY: só letras. TRACO: 2 fileiras + tokens num gesto só.
     * HIBRIDO: começo de palavra no QWERTY; depois da 1ª letra, a grade continua a palavra;
     * quando a palavra termina, volta ao QWERTY.
     */
    private enum class Mode { QWERTY, HIBRIDO, TRACO }
    private enum class Layer { LETTERS, SYM1, SYM2 }
    private enum class Shift { OFF, ONCE, LOCK }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    // ---- modelo de frases (fila própria: não atrasa as sugestões de palavra)
    private val phraseExec = Executors.newSingleThreadExecutor()
    @Volatile private var phraseModel: dev.trechos.phrase.PhraseModel? = null
    @Volatile private var phraseStamp = -1L
    @Volatile private var phraseGen = 0
    private var phrasesOn = true
    private var phraseStrip: LinearLayout? = null
    private var phraseText: TextView? = null
    private var phraseCycle: TextView? = null
    private var phraseIcon: TextView? = null
    // experimento: escolher a frase com o olhar (câmera só com o teclado aberto)
    private var gaze: dev.trechos.gaze.GazeTracker? = null
    private var gazeOn = false
    private var gazeZone = -1
    private var gazeFailed = false
    private var phraseSugs: List<dev.trechos.phrase.PhraseAlign.Suggestion> = emptyList()
    private var phraseIdx = 0
    private val phraseRunnable = Runnable { runPhrase() }

    /** Um modelo por idioma, carregado só quando é usado. A memória pessoal é compartilhada. */
    private val predictors = java.util.concurrent.ConcurrentHashMap<String, Predictor>()
    @Volatile private var userStore: UserStore? = null

    /** Idioma ativo (o espaço mostra o nome; segurar o espaço troca). */
    @Volatile private var language = "pt"
    private var languages = listOf("pt", "en")

    private val predictor: Predictor? get() = predictors[language]
    private var sqliteStore: SqliteUserStore? = null
    private var loadedVersion = -1L

    private lateinit var prefs: android.content.SharedPreferences

    // configurações (vêm da tela de configurações; ver Prefs)
    private var heightScale = 1f
    private var layoutMode = Prefs.LAYOUT_NORMAL
    private var floatWidth = 0.75f
    private var haptic = true
    private var previewOn = true
    private val prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        main.post { onPrefChanged(key) }
    }
    private var mode = Mode.QWERTY

    // modo híbrido: a grade está à mostra agora? / o usuário pediu uma letra avulsa (tecla abc)?
    private var hybridGrid = false
    private var hybridQwerty: View? = null

    // "token embaixo do dedo": último ponto tocado (tela) e quando a grade apareceu
    private var fingerX = -1f
    private var fingerY = -1f
    // ---- telemetria (só no aparelho; nunca guarda o texto)
    private var telemetry: Telemetry? = null
    private var lastEventAt = 0L

    private val dayFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)

    /** Registra uma ação: de onde veio, quantos caracteres e quanto tempo desde a anterior. */
    private fun track(source: String, chars: Int) {
        if (isPasswordField() || numeric) return
        val now = System.currentTimeMillis()
        val gap = if (lastEventAt == 0L || now - lastEventAt > Telemetry.PAUSE_MS) -1L else now - lastEventAt
        lastEventAt = now
        val t = telemetry ?: return
        val m = mode.name
        val day = dayFormat.format(java.util.Date(now))
        bg { t.record(now, day, m, source, chars, gap) }
    }

    // ---- swipe de palavras (QWERTY)
    private var swipeOn = true
    private val gestureLayers = ArrayList<GestureLayer>()
    private var trail: TrailView? = null
    private val segment = ArrayList<FloatArray>()
    private var inSpace = false
    private var gestureKeys: Map<Char, FloatArray> = emptyMap()
    private var gestureKeyW = 1f
    private var spaceRect = android.graphics.Rect()
    /** Palavras alternativas do último swipe (aparecem na barra; tocar troca a palavra). */
    private var gestureAlts: List<String> = emptyList()
    private var lastGesture = ""
    @Volatile private var gestureContext = ""
    /** As alternativas na barra são tokens (gesto calmo da grade), não palavras do swipe. */
    private var altsAreTokens = false

    // ---- gesto calmo na grade do Híbrido: nada é escrito no caminho; decide ao soltar
    private var calmActive = false
    private var calmCell: KeyView? = null
    private var calmEnterAt = 0L
    private var calmMoved = false
    private var calmDownX = 0f
    private var calmDownY = 0f
    private val calmDwell = HashMap<KeyView, Long>()

    // ---- modo Traço (grade espacial + escolha por traço)
    private var pauseMs = 220L
    private var traceActive = false
    private var traceCell: KeyView? = null
    private var traceIsStart = false
    private var traceEnterAt = 0L
    private val traceDirIn = FloatArray(2)
    private var traceLastX = 0f
    private var traceLastY = 0f
    /** Últimos pontos do traço: a direção é medida sobre eles (menos sensível a tremor). */
    private val traceRecent = ArrayDeque<FloatArray>()
    private var traceCommittedHere = false
    private var traceCommitting = false
    private var traceTrail: TrailView? = null
    // Traço em duas camadas: letras fixas em cima (swipe) e tokens embaixo (atalhos)
    private val traceLetterKeys = ArrayList<Pair<KeyView, String>>()
    private var traceLettersBlock: View? = null
    private var traceInLetters = false

    /** Swipe abreviado ("prcs" → preciso) ligado. */
    @Volatile private var abbrOn = true
    private val traceSeg = ArrayList<FloatArray>()
    private var stripDownX = 0f
    private var stripDownY = 0f
    private var stripDecided = false
    /** Balão acima do dedo com o token da célula sob ele (o dedo cobre a célula). */
    private var traceBubble: TextView? = null
    /** Atualização adiada da célula sob o dedo (ela não muda enquanto o dedo está nela). */
    private var tracePending: Triple<KeyView, String?, Int>? = null
    private var gridSpaceKey: KeyView? = null
    private var gridBackKey: KeyView? = null

    /** Híbrido: palavra com letras suficientes; o próximo toque numa letra faz a grade nascer sob o dedo. */
    private var gridArmed = false
    private var armedCell: KeyView? = null
    private var hybridLetters = 4
    private var hybridGridView: View? = null
    private var forceLetters = false

    /** A grade de tokens está na tela (modo grade, ou híbrido no meio de uma palavra). */
    private val gridShown get() = mode == Mode.TRACO || (mode == Mode.HIBRIDO && hybridGrid)
    private var layer = Layer.LETTERS
    private var shift = Shift.OFF

    // estado de edição
    private var generation = 0
    private var pieces: List<String> = emptyList()
    private var page = 0
    private var words: List<String> = emptyList()
    private var letters: List<String> = emptyList()
    /** token -> como o começo da palavra deve ficar (acento que você não digitou). */
    private var pieceFixes: Map<String, String> = emptyMap()
    /** Última correção automática (como ficou, como você escreveu): o apagar logo em seguida desfaz. */
    private var undoFix: Pair<String, String>? = null
    private var numeric = false
    private var phone = false
    private val pieceStack = ArrayDeque<String>()
    private var lastAutoSpace = false
    private var learningEnabled = true

    // área de transferência
    private lateinit var clipboard: ClipboardManager
    private lateinit var clipStore: ClipStore
    private var lastClipText: String? = null
    private var lastClipAt = 0L
    private var lastClipStamp = 0L
    private var chipUsed = true
    /** O painel de emojis / prints / copiados está aberto no lugar das teclas. */
    private var clipOpen = false
    private enum class PanelTab { EMOJI, PRINTS, COPIED }
    private var panelTab = PanelTab.EMOJI
    /** Categoria de emoji mostrada: -1 = recentes. */
    private var emojiCategory = -1
    private val tabViews = HashMap<PanelTab, TextView>()
    private var trashButton: View? = null
    /** Ao voltar da tela de permissão, reabre a aba de prints. */
    private var reopenPrints = false
    // prints: leitura e miniaturas em outra fila, para não atrasar a previsão
    private val mediaWorker = Executors.newSingleThreadExecutor()
    private val thumbs = android.util.LruCache<Long, android.graphics.Bitmap>(48)
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { onClipChanged() }

    // views
    private lateinit var root: KeyboardRoot
    private lateinit var column: LinearLayout
    private lateinit var overlay: FrameLayout
    private lateinit var barNormal: LinearLayout
    private lateinit var barClip: LinearLayout
    private lateinit var suggestionsRow: LinearLayout
    private lateinit var chip: TextView
    private lateinit var body: FrameLayout
    private val wordViews = ArrayList<KeyView>()
    private val cellViews = ArrayList<KeyView>()
    private val letterViews = ArrayList<KeyView>()
    private var lettersScroll: HorizontalScrollView? = null
    private var pageButton: KeyView? = null
    private var shiftView: KeyView? = null
    private val letterKeys = ArrayList<Pair<KeyView, String>>()
    private val spaceViews = ArrayList<KeyView>()

    // popups (prévia da tecla, acentos, menu)
    private var preview: TextView? = null
    private var accentPanel: View? = null
    private var accentCells: List<TextView> = emptyList()
    private var accentCenters: List<Pair<Float, Float>> = emptyList()
    private var accentOptions: List<String> = emptyList()
    private var accentSel = 0
    private var menuViews: List<View> = emptyList()

    // ---------------------------------------------------------------- ciclo de vida

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        telemetry = try { Telemetry(this) } catch (_: Exception) { null }
        val savedMode = prefs.getString(KEY_MODE, Mode.QWERTY.name)
        // "FLUXO" era o nome antigo do modo Traço; Grade e Glifos saíram (viram o Híbrido)
        mode = when (savedMode) {
            "FLUXO" -> Mode.TRACO
            "TRECHOS", "GLIFO" -> Mode.HIBRIDO
            else -> Mode.values().firstOrNull { it.name == savedMode } ?: Mode.QWERTY
        }
        clipStore = ClipStore(File(filesDir, ClipStore.FILE)).also { it.load() }
        clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.addPrimaryClipChangedListener(clipListener)
        readSettings()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        loadModel()
    }

    override fun onDestroy() {
        stopGaze()
        clipboard.removePrimaryClipChangedListener(clipListener)
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        worker.shutdownNow()
        mediaWorker.shutdownNow()
        phraseExec.execute { phraseModel?.close(); phraseModel = null }
        phraseExec.shutdown()
        sqliteStore?.close()
        telemetry?.close()
        super.onDestroy()
    }

    /** Recomeça do zero (na criação e quando o aprendizado é apagado): reabre a memória e o idioma ativo. */
    private fun loadModel() {
        loadedVersion = prefs.getLong(KEY_RESET, 0L)
        predictors.clear()
        bg {
            userStore = openUserStore()
        }
        ensureLanguage(language)
    }

    /** Carrega o modelo do idioma [lang] em segundo plano, se ainda não estiver carregado. */
    private fun ensureLanguage(lang: String) {
        if (predictors.containsKey(lang)) { main.post { refresh() }; return }
        bg {
            if (predictors.containsKey(lang)) return@bg
            val p = Predictor(lang)
            val file = LANGUAGE_FILES[lang] ?: return@bg
            assets.open(file).bufferedReader().useLines { p.loadWordList(it, 1f) }
            if (lang == "pt") p.learnText(assets.open("frases.txt").bufferedReader().readText(), 1f)
            val store = userStore ?: openUserStore().also { userStore = it }
            p.userStore = store
            // vocabulário pessoal deste idioma (e, no português, o histórico de antes da separação)
            val learned = store.followers(Predictor.vocabKey(lang), 5000).entries.toMutableList()
            if (lang == "pt") learned += store.followers("", 5000).entries
            // Faxina das palavras aprendidas por engano (erros de digitação que viraram sugestão):
            // as que parecem erro de uma palavra conhecida e, na primeira vez, as que só apareceram
            // uma vez. Palavras do vocabulário de outro idioma ficam.
            val firstClean = !prefs.getBoolean(Prefs.VOCAB_CLEANED + lang, false)
            val others = languages.filter { it != lang }
            val junk = learned.filter { (w, c) ->
                !p.isKnown(w) && (p.looksLikeTypo(w) || (firstClean && c <= 1.001f))
            }.map { it.key }.toSet().filter { w -> others.none { store.count(Predictor.vocabKey(it), w) > 0f } }
            junk.forEach { store.forget(it) }
            if (firstClean) prefs.edit().putBoolean(Prefs.VOCAB_CLEANED + lang, true).apply()
            for ((w, c) in learned) if (w !in junk) p.addUserWord(w, c, USER_WEIGHT)
            p.warmUp()
            p.abbreviations = abbrOn
            predictors[lang] = p
            main.post { refresh() }
        }
    }

    /** Troca o idioma ativo (segurar o espaço), mostrando o novo nome na barra de espaço. */
    private fun switchLanguage() {
        if (languages.size < 2) return
        val next = languages[(languages.indexOf(language) + 1).mod(languages.size)]
        prefs.edit().putString(Prefs.LANGUAGE, next).apply()   // o listener de preferências aplica (setLanguage)
    }

    private fun setLanguage(lang: String) {
        language = lang
        spaceViews.forEach { k ->
            k.label = LANGUAGE_NAMES[lang] ?: lang
            pop(k, k.width / 2f, k.height / 2f, from = 0.92f, duration = 160)
        }
        ensureLanguage(lang)
    }

    private fun historyFile() = File(filesDir, HISTORY)

    /**
     * Roda em segundo plano. Se algo falhar, o erro é registrado (CrashLog) e o teclado
     * segue funcionando, em vez de o Android fechar o app inteiro.
     */
    private fun bg(task: () -> Unit) {
        try {
            worker.execute {
                try { task() } catch (t: Throwable) { CrashLog.record(this, t) }
            }
        } catch (_: Exception) {
            // executor já encerrado (serviço sendo destruído)
        }
    }

    /**
     * Abre a memória pessoal (SQLite), faz a faxina, migra o histórico antigo
     * (arquivo de pares de palavras) e coloca as palavras aprendidas no vocabulário.
     * Se o banco falhar por algum motivo, o teclado segue com uma memória temporária.
     */
    private fun openUserStore(): UserStore = try {
        sqliteStore?.close()
        val store = SqliteUserStore(this)
        sqliteStore = store
        store.prune()
        historyFile().takeIf { it.exists() }?.let { f ->
            f.forEachLine { line ->
                val tab = line.indexOf('\t')
                if (tab > 0) {
                    val prev = line.substring(0, tab)
                    store.learn(if (prev == Predictor.START) emptyList() else listOf(prev), line.substring(tab + 1))
                }
            }
            f.delete()
        }
        store
    } catch (_: Exception) {
        MemoryUserStore()
    }

    private fun readSettings() {
        heightScale = prefs.getFloat(Prefs.HEIGHT, 1f).coerceIn(0.8f, 1.3f)
        layoutMode = prefs.getString(Prefs.LAYOUT, Prefs.LAYOUT_NORMAL) ?: Prefs.LAYOUT_NORMAL
        floatWidth = prefs.getFloat(Prefs.FLOAT_WIDTH, 0.75f).coerceIn(0.45f, 1f)
        haptic = prefs.getBoolean(Prefs.HAPTIC, true)
        previewOn = prefs.getBoolean(Prefs.PREVIEW, true)
        hybridLetters = prefs.getInt(Prefs.HYBRID_LETTERS, 4).coerceIn(2, 5)
        swipeOn = prefs.getBoolean(Prefs.SWIPE, true)
        abbrOn = prefs.getBoolean(Prefs.SWIPE_ABBR, true)
        predictors.values.forEach { it.abbreviations = abbrOn }
        pauseMs = prefs.getInt(Prefs.DWELL_MS, 220).coerceIn(100, 600).toLong()
        applyTheme(KeyboardTheme.byId(prefs.getString(Prefs.THEME, null)))
        autoToken = prefs.getBoolean(Prefs.AUTO_TOKEN, true)
        phrasesOn = prefs.getBoolean(Prefs.PHRASES, true)
        gazeOn = prefs.getBoolean(dev.trechos.gaze.GazeCore.PREF_ON, false)
        ensurePhraseModel()
        languages = (prefs.getString(Prefs.LANGUAGES, "pt,en") ?: "pt,en")
            .split(',').filter { it in LANGUAGE_FILES }.ifEmpty { listOf("pt") }
        val saved = prefs.getString(Prefs.LANGUAGE, languages.first()) ?: languages.first()
        language = if (saved in languages) saved else languages.first()
    }

    /** A tela de configurações mudou algo: o teclado se ajusta na hora. */
    private fun onPrefChanged(key: String?) {
        when {
            key != null && key in Prefs.LAYOUT_KEYS -> {
                readSettings()
                if (::root.isInitialized) setInputView(onCreateInputView())
            }
            key == Prefs.HAPTIC -> haptic = prefs.getBoolean(Prefs.HAPTIC, true)
            key == Prefs.METRICS_RESET -> {
                val t = telemetry
                bg { try { t?.writableDatabase?.delete("ev", null, null) } catch (_: Exception) {} }
                lastEventAt = 0L
            }
            key == Prefs.HYBRID_LETTERS || key == Prefs.AUTO_TOKEN || key == Prefs.SWIPE || key == Prefs.DWELL_MS || key == Prefs.SWIPE_ABBR -> {
                readSettings()
                gestureLayers.forEach { it.swipeEnabled = swipeOn }
            }
            key == Prefs.LANGUAGES || key == Prefs.LANGUAGE -> {
                readSettings()
                setLanguage(language)
            }
            key == dev.trechos.gaze.GazeCore.PREF_ON || key == dev.trechos.gaze.GazeCore.PREF_CAL -> {
                gazeOn = prefs.getBoolean(dev.trechos.gaze.GazeCore.PREF_ON, false)
                gazeFailed = false
                stopGaze()
                if (isInputViewShown) updateGaze()
            }
            key == Prefs.RESET -> loadModel()
            key == Prefs.CLIP_RESET -> {
                clipStore.clearAll()
                lastClipText = null
                updateBar()
                if (clipOpen) showClipPanel()
            }
        }
    }

    /** Largura útil do teclado em px (menor no modo de uma mão e no flutuante). */
    private fun boardWidth(): Int {
        val screen = resources.displayMetrics.widthPixels
        return when (layoutMode) {
            Prefs.LAYOUT_LEFT, Prefs.LAYOUT_RIGHT -> (screen * Prefs.ONE_HAND_WIDTH).toInt()
            Prefs.LAYOUT_FLOATING -> (screen * floatWidth).toInt()
            else -> screen
        }
    }

    override fun onCreateInputView(): View {
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // "this@..." porque dentro do apply "layoutMode" seria o getLayoutMode() da View
            if (this@TrechosKeyboardService.layoutMode == Prefs.LAYOUT_NORMAL) {
                // painel com os cantos de cima arredondados, como uma folha que sobe da base
                // aro de luz: forte no topo e some logo nas laterais; a base encosta na tela,
                // então fica sem brilho (senão aparece uma linha embaixo da última fileira)
                background = RimDrawable(BG, RIM, key = 0.9f, bounce = 0f, strokePx = hairline().toFloat(),
                    topRadius = dp(24).toFloat(), bottomRadius = 0f, fade = dp(32).toFloat())
            } else {
                setBackgroundColor(BG)
            }
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        // faixa de frases do modelo, acima da barra de palavras (só com o modelo importado)
        phraseStrip = null
        if (phrasesOn && dev.trechos.phrase.PhraseModel.isInstalled(phraseDir())) {
            column.addView(buildPhraseStrip(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(-dp(4), 0, -dp(4), 0)
            })
        }
        // sem fundo próprio: a barra é da mesma cor do painel (e não cobre os cantos arredondados)
        val barFrame = FrameLayout(this)
        barNormal = buildBar()
        barClip = buildClipBar()
        barFrame.addView(barNormal, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(BAR_H)))
        barFrame.addView(barClip, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(BAR_H)))
        barClip.visibility = View.GONE
        column.addView(barFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(BAR_H)).apply {
            setMargins(-dp(4), 0, -dp(4), dp(4))
        })
        body = FrameLayout(this)
        column.addView(body)
        overlay = FrameLayout(this)
        preview = null

        val content: View = when (layoutMode) {
            Prefs.LAYOUT_LEFT, Prefs.LAYOUT_RIGHT -> oneHanded(column)
            Prefs.LAYOUT_FLOATING -> floatingCard(column)
            else -> column
        }
        // o tamanho do teclado vem só das teclas; popups ficam por cima sem empurrar nada
        // (fora do apply: lá dentro, "layoutMode" seria o getLayoutMode() da própria View)
        val isFloating = layoutMode == Prefs.LAYOUT_FLOATING
        val savedX = prefs.getFloat(Prefs.FLOAT_X, -1f)
        val savedY = prefs.getFloat(Prefs.FLOAT_Y, -1f)
        root = KeyboardRoot(this, content, overlay)
        root.floating = isFloating
        root.floatX = savedX
        root.floatY = savedY
        clipOpen = false
        buildBody()
        return root
    }

    /** Uma mão: o teclado mais estreito de um lado e, do outro, botões para trocar de lado ou expandir. */
    private fun oneHanded(board: View): View {
        val left = layoutMode == Prefs.LAYOUT_LEFT
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(BG) }
        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        side.addView(kv(bg = FN_BG, iconRes = if (left) R.drawable.ic_arrow_line_right else R.drawable.ic_arrow_line_left) {
            prefs.edit().putString(Prefs.LAYOUT, if (left) Prefs.LAYOUT_RIGHT else Prefs.LAYOUT_LEFT).apply()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(64)))
        side.addView(kv(bg = FN_BG, iconRes = R.drawable.ic_arrows_out) {
            prefs.edit().putString(Prefs.LAYOUT, Prefs.LAYOUT_NORMAL).apply()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(64)))
        val boardLp = LinearLayout.LayoutParams(boardWidth(), LinearLayout.LayoutParams.WRAP_CONTENT)
        val sideLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        if (left) { row.addView(board, boardLp); row.addView(side, sideLp) }
        else { row.addView(side, sideLp); row.addView(board, boardLp) }
        return row
    }

    /**
     * Flutuante: um card solto com uma alça em cima.
     * Arrastar a alça move o card; o botão da direita muda a largura arrastando;
     * o da esquerda devolve o teclado para baixo (modo normal).
     */
    private fun floatingCard(board: View): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = RimDrawable(BG, RIM, key = 0.9f, bounce = 0.45f, strokePx = hairline().toFloat(),
                topRadius = dp(18).toFloat(), bottomRadius = dp(18).toFloat(), fade = dp(56).toFloat())
            clipToOutline = true
            elevation = dp(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(boardWidth(), FrameLayout.LayoutParams.WRAP_CONTENT)
        }
        val handle = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        handle.addView(kv(bg = 0, iconRes = R.drawable.ic_rows) {
            prefs.edit().putString(Prefs.LAYOUT, Prefs.LAYOUT_NORMAL).apply()
        }, LinearLayout.LayoutParams(dp(48), dp(30)))
        val grip = kv(bg = 0, iconRes = R.drawable.ic_dots_six)
        var lastX = 0f
        var lastY = 0f
        grip.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = ev.rawX; lastY = ev.rawY }
                MotionEvent.ACTION_MOVE -> {
                    root.moveBy(ev.rawX - lastX, ev.rawY - lastY)
                    lastX = ev.rawX; lastY = ev.rawY
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.edit().putFloat(Prefs.FLOAT_X, root.floatX).putFloat(Prefs.FLOAT_Y, root.floatY).apply()
                    root.requestLayout()   // recalcula a área de toque do card
                }
            }
            true
        }
        handle.addView(grip, LinearLayout.LayoutParams(0, dp(30), 1f))
        val resize = kv(bg = 0, iconRes = R.drawable.ic_arrows_out)
        var startX = 0f
        var startW = 0
        resize.setOnTouchListener { _, ev ->
            val screen = resources.displayMetrics.widthPixels
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startX = ev.rawX; startW = card.width }
                MotionEvent.ACTION_MOVE -> {
                    val w = (startW + (ev.rawX - startX)).toInt().coerceIn((screen * 0.45f).toInt(), screen)
                    card.layoutParams = card.layoutParams.apply { width = w }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.edit().putFloat(Prefs.FLOAT_WIDTH, card.width.toFloat() / screen).apply()
                }
            }
            true
        }
        handle.addView(resize, LinearLayout.LayoutParams(dp(48), dp(30)))
        card.addView(handle)
        card.addView(board)
        return card
    }

    /** No modo flutuante, só o card capta toques; o app embaixo continua usável e não é empurrado. */
    override fun onComputeInsets(outInsets: InputMethodService.Insets) {
        super.onComputeInsets(outInsets)
        if (!::root.isInitialized || !root.floating || !root.isAttachedToWindow) return
        val loc = IntArray(2)
        root.getLocationInWindow(loc)
        val bottom = loc[1] + root.height
        outInsets.contentTopInsets = bottom
        outInsets.visibleTopInsets = bottom
        outInsets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION
        val r = if (menuViews.isNotEmpty()) android.graphics.Rect(0, 0, root.width, root.height) else root.cardRect()
        r.offset(loc[0], loc[1])
        outInsets.touchableRegion.set(r)
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (prefs.getLong(KEY_RESET, 0L) != loadedVersion) loadModel()
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        val cls = info.inputType and InputType.TYPE_MASK_CLASS
        learningEnabled = prefs.getBoolean(KEY_LEARN, true) &&
            variation != InputType.TYPE_TEXT_VARIATION_PASSWORD &&
            variation != InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD &&
            variation != InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD &&
            cls != InputType.TYPE_CLASS_NUMBER
        phone = cls == InputType.TYPE_CLASS_PHONE
        numeric = phone || cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_DATETIME
        layer = Layer.LETTERS
        shift = Shift.OFF
        pieceStack.clear()
        lastAutoSpace = false
        checkRecentClip()
        documentWords = emptyMap()
        refreshCount = 0   // força reler o documento do novo campo no próximo refresh
        if (clipOpen) closeClipboard() else { hideOverlay(); buildBody() }
        if (reopenPrints) {
            reopenPrints = false
            if (hasMediaPermission()) { panelTab = PanelTab.PRINTS; openClipboard() }
        }
        refresh()
        updateGaze()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopGaze()
        hideOverlay()
        super.onFinishInputView(finishingInput)
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        refresh()
    }

    // ---------------------------------------------------------------- previsão

    private fun textBefore(): String =
        currentInputConnection?.getTextBeforeCursor(160, 0)?.toString() ?: ""

    // palavras do documento inteiro (antes e depois do cursor), relidas de tempos em tempos
    @Volatile private var documentWords: Map<String, Int> = emptyMap()
    private var refreshCount = 0

    /**
     * Lê o documento inteiro (até ~40 mil caracteres) e conta as palavras, em segundo plano.
     * É o "contexto do input": nomes e termos que já estão no texto viram sugestões.
     * Fica só em memória; campos de senha são ignorados.
     */
    private fun scanDocument() {
        if (isPasswordField()) { documentWords = emptyMap(); return }
        val ic = currentInputConnection ?: return
        val before = try { ic.getTextBeforeCursor(12_000, 0)?.toString() } catch (_: Exception) { null }.orEmpty()
        val after = try { ic.getTextAfterCursor(4_000, 0)?.toString() } catch (_: Exception) { null }.orEmpty()
        // o que a outra pessoa escreveu por último nesta conversa (das notificações, só em memória)
        val chat = ChatContext.latest(currentInputEditorInfo?.packageName)
            ?.messages?.joinToString(" ") { it.text }.orEmpty()
        bg {
            val counts = HashMap<String, Int>()
            for (m in DOC_WORD.findAll((before + " " + after).lowercase())) {
                val w = m.value
                if (w.length >= 3) counts[w] = (counts[w] ?: 0) + 1
            }
            // palavras da mensagem recebida valem mais: a resposta costuma retomar os termos dela
            for (m in DOC_WORD.findAll(chat.lowercase())) {
                val w = m.value
                if (w.length >= 3) counts[w] = (counts[w] ?: 0) + 2
            }
            documentWords = counts
        }
    }

    private fun isPasswordField(): Boolean {
        val v = (currentInputEditorInfo?.inputType ?: 0) and InputType.TYPE_MASK_VARIATION
        return v == InputType.TYPE_TEXT_VARIATION_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }

    /**
     * Campos em que trocar o que você digita atrapalha mais do que ajuda: senha, e-mail, endereço
     * web e os que o próprio app pede sem sugestões. Neles a grade do Híbrido e o swipe ficam
     * desligados (as letras saem exatamente como tocadas); a barra só sugere, nunca troca.
     */
    private fun plainField(): Boolean {
        val t = currentInputEditorInfo?.inputType ?: return false
        if (t and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
        val v = t and InputType.TYPE_MASK_VARIATION
        return isPasswordField() || v == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
            v == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS || v == InputType.TYPE_TEXT_VARIATION_URI ||
            (t and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0
    }

    /** Texto mais longo, só para a previsão: alimenta o cache da conversa. */
    private fun contextText(): String =
        currentInputConnection?.getTextBeforeCursor(2000, 0)?.toString() ?: ""

    private fun refresh() {
        if (!::root.isInitialized) return
        val p = predictor
        if (p == null) {
            showWords(listOf("carregando…"), clickable = false)
            showPieces(emptyList())
            return
        }
        val before = contextText()
        val gen = ++generation
        updateBar()
        if (numeric) { showWords(emptyList(), clickable = false); return }
        // senha: nada de sugestão (nem lida pelo previsor)
        if (isPasswordField()) { updateHybrid(before); showWords(emptyList(), clickable = false); return }
        updateHybrid(before)
        val wantGrid = gridShown || (mode == Mode.HIBRIDO && gridArmed)
        // relê o documento de vez em quando (o texto muda enquanto você escreve)
        if (refreshCount++ % 60 == 0) scanDocument()
        schedulePhrase()
        bg {
            p.documentWords = documentWords   // lido aqui: a leitura do documento roda antes, na mesma fila
            val ws = p.completions(before, 3)
            // no Traço cada região precisa do seu melhor token: pede mais candidatos
            val pr = if (wantGrid) p.predict(before, if (mode == Mode.TRACO) 80 else 18, ALL_LETTERS) else null
            main.post {
                if (gen != generation) return@post
                words = ws
                pieces = pr?.pieces ?: emptyList()
                pieceFixes = pr?.fixes ?: emptyMap()
                letters = pr?.letters ?: emptyList()
                page = 0
                if (gestureAlts.isNotEmpty() && lastGesture.isNotEmpty() && textBefore().endsWith(lastGesture)) {
                    words = gestureAlts   // logo depois de um swipe: a barra mostra as outras leituras do traço
                    showWords(gestureAlts, clickable = true)
                } else {
                    gestureAlts = emptyList()
                    showWords(ws.map { caseLike(before, it, wholeWord = true) }, clickable = true)
                }
                showPieces(pieces)

            }
        }
    }

    private fun showWords(list: List<String>, clickable: Boolean) {
        wordViews.forEachIndexed { i, tv ->
            tv.label = list.getOrNull(i) ?: ""
            tv.isEnabled = clickable && i < list.size
        }
    }

    private fun showPieces(list: List<String>) {
        if (!gridShown) return
        if (mode == Mode.TRACO) { showTraceTokens(list); return }
        val before = textBefore()
        val pageItems = list.drop(page * 9).take(9)
        cellViews.forEach { it.label = ""; it.isEnabled = false; it.tag = null }
        val order = cellOrder()
        pageItems.forEachIndexed { rank, s ->
            val cell = cellViews.getOrNull(order[rank]) ?: return@forEachIndexed
            val shown = caseLike(before, s, wholeWord = false)
            // o espaço no fim do token aparece como ␣
            cell.label = shown.replace(' ', '␣')
            cell.tag = shown
            cell.isEnabled = true
        }
        updateLettersStrip()
        val pages = maxOf(1, (list.size + 8) / 9)
        pageButton?.label = if (pages > 1) "⟳ ${page + 1}/$pages" else "⟳"
    }

    /** Faixa de letras (em cima da grade): todas as letras, da mais provável para a menos. */
    private fun updateLettersStrip() {
        val before = textBefore()
        lettersScroll?.scrollTo(0, 0)
        letterViews.forEachIndexed { i, tv ->
            val shown = letters.getOrNull(i)?.let { caseLike(before, it, wholeWord = false) }
            tv.label = shown ?: ""
            tv.tag = shown
            tv.visibility = if (shown == null) View.GONE else View.VISIBLE
        }
    }

    /** Ajusta maiúsculas do trecho/palavra conforme o que já foi digitado. */
    private fun caseLike(before: String, s: String, wholeWord: Boolean): String {
        if (s.isEmpty()) return s
        var i = before.length
        while (i > 0 && before[i - 1].isLetter()) i--
        val prefix = before.substring(i)
        val atStart = prefix.isEmpty()
        return when {
            prefix.length >= 2 && prefix.all { it.isUpperCase() } -> s.uppercase()
            shift == Shift.LOCK -> s.uppercase()
            wholeWord && prefix.firstOrNull()?.isUpperCase() == true -> s.replaceFirstChar { it.uppercaseChar() }
            atStart && (shift == Shift.ONCE || autoCaps()) -> s.replaceFirstChar { it.uppercaseChar() }
            else -> s
        }
    }

    private fun autoCaps(): Boolean {
        val info = currentInputEditorInfo ?: return false
        val ic = currentInputConnection ?: return false
        return ic.getCursorCapsMode(info.inputType) != 0
    }

    // ---------------------------------------------------------------- ações

    private fun commit(text: String) {
        undoFix = null
        currentInputConnection?.commitText(text, 1)
        if (text.isNotEmpty() && !chipUsed) { chipUsed = true; updateBar() }
        if (shift == Shift.ONCE && text.any { it.isLetter() }) {
            shift = Shift.OFF
            refreshShiftUi()   // só troca os rótulos: reconstruir aqui perderia toques de outros dedos
        }
    }

    private fun typeChar(c: String) {
        if (c in GLUED_PUNCT) { punct(c); return }
        track(Telemetry.LETTER, 1)
        forceLetters = false   // híbrido: depois da letra avulsa, a grade volta
        val out = if (shift != Shift.OFF) c.uppercase() else c
        lastAutoSpace = false
        pieceStack.clear()
        commit(out)
    }

    private fun pickPiece(cell: View) {
        val s = cell.tag as? String ?: return
        track(if (traceCommitting) Telemetry.FLOW else Telemetry.TOKEN, s.length)
        // um toque nos primeiros instantes depois da troca para a grade era para uma letra: ignora
        // o próximo token mais provável vai aparecer exatamente aqui
        val loc = IntArray(2)
        cell.getLocationOnScreen(loc)
        fingerX = loc[0] + cell.width / 2f
        fingerY = loc[1] + cell.height / 2f
        val before = textBefore()
        learnChoice(before, s)
        // começo corrigido junto: acento ("informaca" + "o" -> "informação") ou tecla vizinha
        // errada ("intinac" + "ão" -> "intimação")
        val fix = pieceFixes[s.lowercase()]
        var fixedFrom: Pair<String, String>? = null
        if (fix != null) {
            var i = before.length
            while (i > 0 && before[i - 1].isLetter()) i--
            val typed = before.substring(i)
            // mesmo tamanho: acento que faltou ou tecla vizinha errada (o começo é reescrito)
            if (typed.isNotEmpty() && typed.length == fix.length) {
                val fixed = when {
                    typed.length >= 2 && typed.all { it.isUpperCase() } -> fix.uppercase()
                    typed[0].isUpperCase() -> fix.replaceFirstChar { it.uppercaseChar() }
                    else -> fix
                }
                val ic = currentInputConnection
                ic?.beginBatchEdit()
                ic?.deleteSurroundingText(typed.length, 0)
                ic?.commitText(fixed, 1)
                ic?.endBatchEdit()
                fixedFrom = fixed to typed
            }
        }
        pieceStack.addLast(s)
        commit(s)
        fixedFrom?.let { (fixed, typed) -> undoFix = (fixed + s) to (typed + s) }
        lastAutoSpace = s.endsWith(" ")
        // se o token tem espaço, uma palavra acabou: aprende com ela
        val sp = s.lastIndexOf(' ')
        if (sp >= 0) learnFrom(before + s.substring(0, sp + 1))
    }

    /** Letra da barra de sugestões da grade. */
    private fun typeLetter(l: String) {
        track(Telemetry.STRIP, 1)
        fingerX = -1f   // veio da faixa de letras: volta à ordem padrão da grade
        learnChoice(textBefore(), l)
        lastAutoSpace = false
        pieceStack.addLast(l)
        commit(l)
    }

    private fun pickWord(i: Int) {
        val w = words.getOrNull(i) ?: return
        track(Telemetry.WORD, w.length + 1)
        val ic = currentInputConnection ?: return
        // trocar a palavra do último swipe por outra leitura do traço
        if (gestureAlts.isNotEmpty() && lastGesture.isNotEmpty() && textBefore().endsWith(lastGesture)) {
            val replaced = lastGesture
            val context = textBefore().dropLast(replaced.length)   // lido antes de mexer no texto
            ic.beginBatchEdit()
            ic.deleteSurroundingText(replaced.length, 0)
            // alternativa de um gesto da grade: é um token (sem espaço extra); do swipe: palavra + espaço
            val text = if (altsAreTokens) w else "$w "
            commit(text)
            ic.endBatchEdit()
            if (altsAreTokens) {
                rejectPiece(context, replaced)   // o palpite estava errado
                learnChoice(context, w)
                if (pieceStack.lastOrNull() == replaced) pieceStack.removeLastOrNull()
                pieceStack.addLast(text)
            }
            lastGesture = text
            lastAutoSpace = text.endsWith(" ")
            return
        }
        val before = textBefore()
        var start = before.length
        while (start > 0 && before[start - 1].isLetter()) start--
        val prefix = before.substring(start)
        val shown = caseLike(before, w, wholeWord = true)
        ic.beginBatchEdit()
        if (prefix.isNotEmpty()) ic.deleteSurroundingText(prefix.length, 0)
        commit("$shown ")
        ic.endBatchEdit()
        learnFrom(before.substring(0, start) + shown + " ")
        pieceStack.clear()
        lastAutoSpace = true
    }

    private fun space() {
        val before = textBefore()
        // o espaço já foi posto sozinho (depois de sugestão ou pontuação): não dobra
        if (lastAutoSpace && before.endsWith(" ")) { lastAutoSpace = false; return }
        track(Telemetry.SPACE, 1)
        commit(" ")
        learnFrom("$before ")
        pieceStack.clear()
        lastAutoSpace = false
    }

    /**
     * Vírgula, ponto, ?, ! etc.: em português não há espaço antes deles, então o espaço
     * logo depois de uma palavra é tirado (seja automático ou digitado) e volta depois do sinal.
     */
    private fun punct(c: String) {
        track(Telemetry.PUNCT, 1)
        val ic = currentInputConnection ?: return
        val before = textBefore()
        ic.beginBatchEdit()
        if (before.endsWith(" ") && before.length >= 2 && !before[before.length - 2].isWhitespace()) {
            ic.deleteSurroundingText(1, 0)
            commit("$c ")
            lastAutoSpace = true
        } else {
            commit(c)
            lastAutoSpace = false
        }
        ic.endBatchEdit()
        learnFrom(before.trimEnd() + c)
        pieceStack.clear()
    }

    private fun backspace() {
        track(Telemetry.BACKSPACE, -1)
        val ic = currentInputConnection ?: return
        lastAutoSpace = false
        val sel = ic.getSelectedText(0)
        if (!sel.isNullOrEmpty()) { ic.commitText("", 1); return }
        val before = textBefore()
        // logo depois de uma correção automática: o apagar devolve o que você escreveu
        undoFix?.let { (now, was) ->
            undoFix = null
            if (before.endsWith(now)) {
                ic.beginBatchEdit()
                ic.deleteSurroundingText(now.length, 0)
                ic.commitText(was, 1)
                ic.endBatchEdit()
                pieceStack.clear()
                return
            }
        }
        val last = pieceStack.removeLastOrNull()
        if (gridShown && last != null && before.endsWith(last)) {
            ic.deleteSurroundingText(last.length, 0)
            // escolheu e apagou: erro de previsão neste ponto (o contexto é o texto sem o token)
            rejectPiece(before.dropLast(last.length), last)
        } else {
            pieceStack.clear()
            if (before.isEmpty()) {
                sendDownUpKeyEvents(android.view.KeyEvent.KEYCODE_DEL)
            } else {
                // não quebra emojis e outros pares substitutos
                val n = if (before.length >= 2 && Character.isSurrogatePair(before[before.length - 2], before.last())) 2 else 1
                ic.deleteSurroundingText(n, 0)
            }
        }
    }

    /**
     * A ação que o app pediu para o Enter (Enviar, Buscar, Ir, Próximo, Concluir),
     * ou null se o Enter deve pular linha. Campos de várias linhas comuns já vêm com
     * IME_FLAG_NO_ENTER_ACTION; quando o app NÃO põe essa marca (ex.: chat com Enviar),
     * o Enter envia mesmo em campo de várias linhas.
     */
    private fun enterAction(): Int? {
        val opts = currentInputEditorInfo?.imeOptions ?: 0
        val action = opts and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (opts and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        return if (noEnterAction || action == EditorInfo.IME_ACTION_NONE || action == EditorInfo.IME_ACTION_UNSPECIFIED) null else action
    }

    private fun enter() {
        pieceStack.clear()
        lastAutoSpace = false
        val action = enterAction()
        if (action != null) {
            learnFrom(textBefore() + "\n")   // a mensagem enviada também ensina a última palavra
            currentInputConnection?.performEditorAction(action)
        } else {
            newline()
        }
    }

    private fun newline() {
        pieceStack.clear()
        lastAutoSpace = false
        learnFrom(textBefore() + "\n")
        commit("\n")
    }

    /** Tecla Enter com o ícone da ação (avião = Enviar, lupa = Buscar...). Segurar sempre pula linha. */
    private fun enterKey(): KeyView {
        val action = enterAction()
        val icon = when (action) {
            EditorInfo.IME_ACTION_SEND -> R.drawable.ic_send
            EditorInfo.IME_ACTION_SEARCH -> R.drawable.ic_search
            EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_NEXT -> R.drawable.ic_arrow_right
            EditorInfo.IME_ACTION_DONE -> R.drawable.ic_check
            else -> R.drawable.ic_enter
        }
        val k = kv(bg = if (action != null) ACCENT_BG else FN_BG, iconRes = icon) { enter() }
        if (action != null) k.pressedBg = ACCENT_PRESSED
        k.setOnLongClickListener { v -> tap(v); newline(); true }
        return k
    }

    /**
     * Modo híbrido: com uma palavra começada (e sem a tecla abc pedindo letra avulsa),
     * mostra a grade; no começo de palavra, o QWERTY. A troca é um fade curto.
     */
    private fun updateHybrid(before: String) {
        if (mode != Mode.HIBRIDO || clipOpen) return
        if (plainField()) {
            // senha, e-mail, link: QWERTY puro, a grade nunca troca as letras
            setArmed(false)
            if (hybridGrid) { hybridGrid = false; hideOverlay(); showHybrid() }
            return
        }
        var i = before.length
        while (i > 0 && before[i - 1].isLetter()) i--
        val typed = before.length - i
        if (typed == 0) forceLetters = false
        // a grade só entra depois das primeiras letras (menos troca de teclado, menos cansaço)
        val want = typed >= hybridLetters && !forceLetters
        if (!want) {
            // palavra terminou (ou letra avulsa): QWERTY normal
            setArmed(false)
            if (hybridGrid) { hybridGrid = false; hideOverlay(); showHybrid() }
            return
        }
        // letras suficientes: o QWERTY continua; o próximo toque numa letra faz a grade nascer
        if (!hybridGrid) setArmed(true)
    }

    private fun setArmed(on: Boolean) {
        if (gridArmed == on) return
        gridArmed = on
        // aviso discreto: as letras ficam azuladas quando o próximo toque vira token
        for ((k, _) in letterKeys) { k.bg = if (on) ARMED_BG else KEY_BG; k.invalidate() }
    }

    // ================================================================ swipe de palavras

    private fun wrapGesture(qwerty: View): View = GestureLayer(this).apply {
        addView(qwerty)
        swipeEnabled = swipeOn
        threshold = dp(26).toFloat()
        startsOnLetter = { x, y -> layer == Layer.LETTERS && letterKeyAt(x, y) != null }
        // segurou a tecla (popup de acentos aberto, ou quase): é escolha de acento, não swipe
        canStart = { accentPanel == null && !plainField() }
        maxStartMs = LONG_PRESS_MS - 60
        onGestureStart = { pts -> gestureStart(pts) }
        onGestureMove = { x, y -> gestureMove(x, y) }
        onGestureEnd = { gestureEnd() }
        gestureLayers.add(this)
    }

    private fun gestureStart(early: List<FloatArray>) {
        hidePreview(); hideAccents()
        // geometria do teclado agora (centros das letras, largura de tecla, área do espaço)
        val loc = IntArray(2)
        val centers = HashMap<Char, FloatArray>()
        val widths = ArrayList<Float>()
        for ((k, base) in letterKeys) {
            if (!k.isShown) continue
            k.getLocationOnScreen(loc)
            val w = k.width * (1f - k.extraLeft - k.extraRight)
            val left = loc[0] + k.width * k.extraLeft
            centers[base[0]] = floatArrayOf(left + w / 2f, loc[1] + k.height / 2f)
            widths.add(w)
        }
        gestureKeys = centers
        gestureKeyW = widths.sorted().getOrElse(widths.size / 2) { dp(36).toFloat() }
        spaceRect = android.graphics.Rect()
        spaceViews.firstOrNull { it.isShown }?.let { sp ->
            sp.getLocationOnScreen(loc)
            spaceRect.set(loc[0], loc[1], loc[0] + sp.width, loc[1] + sp.height)
        }
        segment.clear(); segment.addAll(early)
        inSpace = false
        val start = textBefore()
        bg { gestureContext = start }
        // rastro do dedo
        val tv = TrailView(this, ACCENT, dp(5).toFloat())
        overlay.addView(tv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        trail = tv
        val o = IntArray(2)
        overlay.getLocationOnScreen(o)
        for (pt in early) tv.add(pt[0] - o[0], pt[1] - o[1])
    }

    private fun gestureMove(x: Float, y: Float) {
        trail?.let { t -> val o = IntArray(2); overlay.getLocationOnScreen(o); t.add(x - o[0], y - o[1]) }
        // passar pelo espaço fecha a palavra e começa a próxima, sem levantar o dedo
        if (spaceRect.contains(x.toInt(), y.toInt())) {
            if (!inSpace) { inSpace = true; finishSegment(); trail?.clear() }
        } else {
            if (inSpace) { inSpace = false; segment.clear() }
            segment.add(floatArrayOf(x, y))
        }
    }

    private fun gestureEnd() {
        if (!inSpace) finishSegment()
        trail?.let { t -> t.animate().alpha(0f).setDuration(150).withEndAction { overlay.removeView(t) }.start() }
        trail = null
    }

    /** Decodifica o trecho do traço (uma palavra) em segundo plano e escreve o resultado na ordem certa. */
    private fun finishSegment() {
        val pts = segment.toList()
        segment.clear()
        if (pts.size < 2) return
        var len = 0f
        for (i in 1 until pts.size) len += kotlin.math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1])
        if (len < gestureKeyW * 0.5f) return
        val p = predictor ?: return
        val keys = gestureKeys
        val kw = gestureKeyW
        bg {
            val words = p.decodeGesture(pts, keys, kw, gestureContext)
            val w = words.firstOrNull() ?: return@bg
            gestureContext += "$w "
            main.post { commitGestureWord(w, words) }
        }
    }

    private fun commitGestureWord(w: String, alts: List<String>) {
        track(Telemetry.SWIPE, w.length + 1)
        val before = textBefore()
        val sep = if (before.isNotEmpty() && before.last().isLetterOrDigit()) " " else ""
        val shown = caseLike(before + sep, w, wholeWord = true)
        commit("$sep$shown ")
        learnFrom("$before$sep$shown ")
        pieceStack.clear()
        lastAutoSpace = true
        lastGesture = "$shown "
        altsAreTokens = false
        gestureAlts = alts.map { caseLike(before + sep, it, wholeWord = true) }
    }

    // ================================================================ gesto calmo (Híbrido)

    /** Probabilidade relativa de um token pela posição dele no ranking da previsão. */
    private fun tokenPrior(cell: KeyView): Double {
        val t = (cell.tag as? String)?.lowercase() ?: return 0.0
        val rank = pieces.indexOfFirst { it.lowercase() == t }
        return if (rank < 0) 0.05 else 1.0 / (1.0 + rank)
    }

    /**
     * Pontuação de cada célula visitada: tempo que o dedo ficou nela (mais o bônus de ter
     * soltado ali) vezes a probabilidade do token. Quanto mais tempo e mais provável, maior.
     */
    private fun calmRanking(endCell: KeyView?): List<KeyView> {
        val scores = HashMap<KeyView, Double>()
        for ((c, ms) in calmDwell) {
            if (c.tag == null) continue
            val time = ms + (if (c === endCell) CALM_END_BONUS_MS else 0L)
            scores[c] = time * (0.35 + tokenPrior(c))
        }
        return scores.entries.sortedByDescending { it.value }.map { it.key }
    }

    private fun calmAccumulate(now: Long) {
        val c = calmCell ?: return
        calmDwell[c] = (calmDwell[c] ?: 0L) + (now - calmEnterAt)
        calmEnterAt = now
        c.progress = ((calmDwell[c] ?: 0L).toFloat() / CALM_FULL_MS).coerceIn(0.1f, 1f)
    }

    /**
     * Gesto calmo na grade do Híbrido: a grade fica parada e NADA é escrito no caminho.
     * As células visitadas enchem uma barrinha conforme o tempo do dedo nelas; o balão mostra o
     * palpite atual. Ao soltar, escreve o token com maior pontuação (tempo x probabilidade,
     * com bônus para onde soltou) e põe os outros na barra de cima para trocar.
     * Tocar sem deslizar continua sendo um toque comum.
     */
    private fun onCalmTouch(ev: MotionEvent) {
        val x = ev.rawX
        val y = ev.rawY
        val now = android.os.SystemClock.uptimeMillis()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                calmActive = true
                calmMoved = false
                calmDwell.clear()
                calmDownX = x; calmDownY = y
                calmCell = keyUnder(cellViews, x, y)?.also { it.isPressed = true }
                calmEnterAt = now
            }
            MotionEvent.ACTION_MOVE -> {
                if (!calmMoved && abs(x - calmDownX) + abs(y - calmDownY) > dp(12)) {
                    calmMoved = true
                    // começou a deslizar: rastro e balão com o palpite
                    val tv = TrailView(this, ACCENT, dp(5).toFloat())
                    overlay.addView(tv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                    traceTrail = tv
                }
                if (!calmMoved) return
                traceTrailAdd(x, y)
                calmAccumulate(now)
                val t = keyUnder(cellViews, x, y)
                if (t !== calmCell) {
                    calmCell?.isPressed = false
                    calmCell = t
                    t?.isPressed = true
                }
                // balão: o palpite de agora (como se soltasse aqui)
                traceCell = calmRanking(calmCell).firstOrNull()
                traceCommittedHere = false
                moveTraceBubble(x, y)
            }
            MotionEvent.ACTION_UP -> {
                calmAccumulate(now)
                val end = calmCell
                val moved = calmMoved
                val ranking = if (moved) calmRanking(end) else emptyList()
                calmEnd()
                if (!moved) { end?.let { pickPiece(it) }; return }
                val best = ranking.firstOrNull() ?: return
                val before = textBefore()
                pickPiece(best)
                val chosen = best.tag as? String ?: return
                // os outros candidatos ficam na barra para trocar com um toque
                val others = ranking.drop(1).mapNotNull { it.tag as? String }.take(3)
                if (others.isNotEmpty()) {
                    altsAreTokens = true
                    lastGesture = chosen
                    gestureAlts = others
                    words = others
                    showWords(others, clickable = true)
                }
            }
            MotionEvent.ACTION_CANCEL -> calmEnd()
        }
    }

    private fun calmEnd() {
        calmActive = false
        calmCell?.isPressed = false
        calmCell = null
        cellViews.forEach { it.progress = 0f }
        traceCell = null
        traceTrail?.let { t -> t.animate().alpha(0f).setDuration(200).withEndAction { overlay.removeView(t) }.start() }
        traceTrail = null
        traceBubble?.let { b -> b.animate().alpha(0f).setDuration(150).withEndAction { overlay.removeView(b) }.start() }
        traceBubble = null
    }

    // ================================================================ modo Traço

    /** Região (0..8) de um token: a célula da grade que corresponde à primeira letra no QWERTY. */
    private fun regionOf(token: String): Int? {
        // "␣de" (termina a palavra e começa a próxima) vai para a região da letra depois do espaço
        val c = token.firstOrNull { it.isLetter() } ?: return null
        val base = Predictor.strip(c.lowercaseChar().toString()).firstOrNull() ?: return null
        val i = REGIONS.indexOfFirst { base in it }
        return if (i >= 0) i else null
    }

    /**
     * Grade espacial: em cada região, o token mais provável que começa com uma letra dela
     * (página 2 = o segundo mais provável). Região sem token mostra a letra mais provável dela.
     * O brilho da célula acompanha a probabilidade (posição no ranking).
     */
    private fun showTracePieces(list: List<String>) {
        val before = textBefore()
        val chosen = arrayOfNulls<String>(9)
        val rankOf = IntArray(9) { 99 }
        val seen = IntArray(9)
        for ((rank, tok) in list.withIndex()) {
            val r = regionOf(tok) ?: continue
            if (chosen[r] != null) continue
            if (seen[r]++ < page) continue
            chosen[r] = tok
            rankOf[r] = rank
        }
        for (l in letters) {
            val r = regionOf(l) ?: continue
            if (chosen[r] == null) { chosen[r] = l; rankOf[r] = 60 }
        }
        // espaço sempre no mesmo lugar: terminar a palavra vira sempre o mesmo movimento
        chosen[SPACE_CELL] = " "
        rankOf[SPACE_CELL] = 0
        cellViews.forEachIndexed { i, cell ->
            val tok = chosen[i]
            val shown = tok?.let { caseLike(before, it, wholeWord = false) }
            // mais provável = mais forte
            val f = 1f - (rankOf[i].coerceAtMost(40) / 40f) * 0.75f
            val bg = android.animation.ArgbEvaluator().evaluate(f, FN_BG, CELL_BG) as Int
            cell.hint = REGION_LABELS[i]
            if (traceActive && cell === traceCell) {
                // o dedo está nesta célula: ela só muda quando o dedo sair
                tracePending = Triple(cell, shown, bg)
                return@forEachIndexed
            }
            applyTraceCell(cell, shown, bg, animate = traceActive)
        }
    }

    private fun applyTraceCell(cell: KeyView, shown: String?, bg: Int, animate: Boolean) {
        val changed = cell.tag != shown
        cell.label = shown?.replace(' ', '␣') ?: ""
        cell.tag = shown
        cell.isEnabled = shown != null
        cell.bg = bg
        cell.invalidate()
        if (animate && changed) {
            // troca suave, em vez de pular de repente
            cell.animate().cancel()
            cell.alpha = 0.3f
            cell.animate().alpha(1f).setDuration(160).start()
        }
    }

    /**
     * Gesto do Traço em duas camadas:
     *  - nas letras, o traço é guardado e interpretado como swipe ao sair das letras ou soltar
     *    (um toque sem deslizar escreve só a letra);
     *  - nos tokens, valem as regras do Traço (início, curva, pausa ou soltar escolhem);
     *  - ir das letras aos tokens escreve a palavra desenhada e segue pelos atalhos.
     */
    private fun onTrace2Touch(ev: MotionEvent) {
        val x = ev.rawX
        val y = ev.rawY
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                traceActive = true
                traceRecent.clear(); traceRecent.addLast(floatArrayOf(x, y))
                prepareTraceKeys()
                val start = textBefore()
                bg { gestureContext = start }
                val tv = TrailView(this, ACCENT, dp(5).toFloat())
                overlay.addView(tv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                traceTrail = tv
                traceTrailAdd(x, y)
                if (inTraceLetters(x, y)) {
                    traceInLetters = true
                    traceSeg.clear(); traceSeg.add(floatArrayOf(x, y))
                    traceLetterAt(x, y)?.isPressed = true
                } else {
                    traceInLetters = false
                    traceEnter(traceTargetAt(x, y), x, y, isStart = true)
                    moveTraceBubble(x, y)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                traceTrailAdd(x, y)
                traceRecent.addLast(floatArrayOf(x, y))
                if (traceRecent.size > 6) traceRecent.removeFirst()
                val nowLetters = inTraceLetters(x, y)
                if (traceInLetters && !nowLetters) {
                    // saiu das letras para os tokens: escreve a palavra desenhada e segue
                    finishTraceLetters(allowTap = false)
                    traceInLetters = false
                    traceEnter(traceTargetAt(x, y), x, y, isStart = false)
                } else if (!traceInLetters && nowLetters) {
                    // voltou para as letras: começa outra palavra
                    traceLeave(x, y)
                    traceCell?.isPressed = false
                    traceCell = null
                    traceInLetters = true
                    traceSeg.clear(); traceSeg.add(floatArrayOf(x, y))
                } else if (traceInLetters) {
                    traceSeg.add(floatArrayOf(x, y))
                } else {
                    val t = traceTargetAt(x, y)
                    if (t !== traceCell) { traceLeave(x, y); traceEnter(t, x, y, isStart = false) }
                    traceLastX = x; traceLastY = y
                }
                if (!traceInLetters) moveTraceBubble(x, y)
            }
            MotionEvent.ACTION_UP -> {
                if (traceInLetters) finishTraceLetters(allowTap = true)
                else traceCell?.let { c -> if (c in cellViews && !traceCommittedHere) traceCommit(c) }
                traceLetterKeys.forEach { it.first.isPressed = false }
                traceEnd()
            }
            MotionEvent.ACTION_CANCEL -> { traceLetterKeys.forEach { it.first.isPressed = false }; traceEnd() }
        }
    }

    private fun inTraceLetters(x: Float, y: Float): Boolean {
        val b = traceLettersBlock ?: return false
        val loc = IntArray(2)
        b.getLocationOnScreen(loc)
        return y >= loc[1] && y < loc[1] + b.height
    }

    /** Geometria das letras do Traço para o decodificador de swipe. */
    private fun prepareTraceKeys() {
        val loc = IntArray(2)
        val centers = HashMap<Char, FloatArray>()
        val widths = ArrayList<Float>()
        for ((k, base) in traceLetterKeys) {
            k.getLocationOnScreen(loc)
            centers[base[0]] = floatArrayOf(loc[0] + k.width / 2f, loc[1] + k.height / 2f)
            widths.add(k.width.toFloat())
        }
        gestureKeys = centers
        gestureKeyW = widths.sorted().getOrElse(widths.size / 2) { dp(26).toFloat() }
    }

    /**
     * Fecha o trecho desenhado nas letras: um toque escreve a letra; um traço é decodificado
     * como swipe. A decodificação espera o resultado (no máx. ~150 ms) para a palavra entrar
     * ANTES de qualquer token escolhido em seguida no mesmo gesto.
     */
    private fun finishTraceLetters(allowTap: Boolean) {
        val pts = traceSeg.toList()
        traceSeg.clear()
        traceLetterKeys.forEach { it.first.isPressed = false }
        if (pts.isEmpty()) return
        var len = 0f
        for (i in 1 until pts.size) len += kotlin.math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1])
        if (len < gestureKeyW * 0.6f) {
            if (!allowTap) return
            val first = pts.first()
            val key = traceLetterAt(first[0], first[1]) ?: return
            traceLetterKeys.firstOrNull { it.first === key }?.second?.let { typeChar(it) }
            return
        }
        val p = predictor ?: return
        val keys = gestureKeys
        val kw = gestureKeyW
        // espera o resultado (no máx. 300 ms) para a palavra entrar antes dos tokens seguintes;
        // se demorar mais, ela entra assim que ficar pronta (nunca se perde)
        val waited = java.util.concurrent.atomic.AtomicBoolean(true)
        var result: List<String> = emptyList()
        val done = java.util.concurrent.CountDownLatch(1)
        bg {
            result = try { p.decodeGesture(pts, keys, kw, gestureContext) } catch (_: Exception) { emptyList() }
            result.firstOrNull()?.let { gestureContext += "$it " }
            done.countDown()
            if (!waited.get()) main.post { result.firstOrNull()?.let { commitGestureWord(it, result) } }
        }
        val inTime = done.await(300, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!inTime) { waited.set(false); return }
        val w = result.firstOrNull() ?: return
        commitGestureWord(w, result)
    }

    private fun traceTargetAt(x: Float, y: Float): KeyView? =
        keyUnder(cellViews, x, y)
            ?: keyUnder(letterViews, x, y)   // letras de cima: dão a direção quando a previsão não acerta
            ?: gridSpaceKey?.let { keyUnder(listOf(it), x, y) }
            ?: gridBackKey?.let { keyUnder(listOf(it), x, y) }

    /**
     * Traço: um gesto só escreve vários tokens.
     *  - a célula onde o dedo começa é escolhida;
     *  - no meio do traço, uma célula só é escolhida se o dedo fizer uma CURVA nela
     *    ou uma PAUSA curta ([pauseMs]); passar reto não escolhe;
     *  - levantar o dedo numa célula escolhe ela;
     *  - entrar no espaço dá espaço; entrar no ⌫ apaga o último token.
     * Como as regiões são fixas, a mesma palavra tende a virar sempre o mesmo desenho.
     */
    private fun onTraceTouch(ev: MotionEvent) {
        val x = ev.rawX
        val y = ev.rawY
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                traceActive = true
                traceRecent.clear()
                traceRecent.addLast(floatArrayOf(x, y))
                traceEnter(traceTargetAt(x, y), x, y, isStart = true)
                val tv = TrailView(this, ACCENT, dp(5).toFloat())
                overlay.addView(tv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                traceTrail = tv
                traceTrailAdd(x, y)
                moveTraceBubble(x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                traceTrailAdd(x, y)
                moveTraceBubble(x, y)
                traceRecent.addLast(floatArrayOf(x, y))
                if (traceRecent.size > 6) traceRecent.removeFirst()
                val t = traceTargetAt(x, y)
                if (t !== traceCell) {
                    traceLeave(x, y)
                    traceEnter(t, x, y, isStart = false)
                }
                traceLastX = x; traceLastY = y
            }
            MotionEvent.ACTION_UP -> {
                // levantar o dedo numa célula escolhe ela
                val c = traceCell
                if (c != null && (c in cellViews || c in letterViews) && !traceCommittedHere) traceCommit(c)
                traceEnd()
            }
            MotionEvent.ACTION_CANCEL -> traceEnd()
        }
    }

    private fun traceEnter(t: KeyView?, x: Float, y: Float, isStart: Boolean) {
        traceCell?.isPressed = false
        tracePending?.let { (cell, shown, bg) -> if (cell !== t) { applyTraceCell(cell, shown, bg, animate = true); tracePending = null } }
        traceCell = t
        traceIsStart = isStart
        traceEnterAt = android.os.SystemClock.uptimeMillis()
        // direção de entrada: dos pontos recentes até aqui
        val ref = traceRecent.firstOrNull()
        traceDirIn[0] = if (ref != null) x - ref[0] else 0f
        traceDirIn[1] = if (ref != null) y - ref[1] else 0f
        traceLastX = x; traceLastY = y
        traceCommittedHere = false
        t?.isPressed = true
        if (!isStart) when {
            t === gridSpaceKey -> { space(); traceCommittedHere = true }
            t === gridBackKey -> { backspace(); traceCommittedHere = true }
        }
    }

    /** Saindo de uma célula: escolhe se foi o começo do traço, se houve curva ou se houve pausa. */
    private fun traceLeave(x: Float, y: Float) {
        val c = traceCell ?: return
        c.isPressed = false
        if ((c !in cellViews && c !in letterViews) || traceCommittedHere) return
        // direção de saída: dos pontos recentes até a borda da célula
        val ref = traceRecent.firstOrNull()
        val outX = if (ref != null) x - ref[0] else 0f
        val outY = if (ref != null) y - ref[1] else 0f
        val inLen = kotlin.math.hypot(traceDirIn[0], traceDirIn[1])
        val outLen = kotlin.math.hypot(outX, outY)
        val turned = inLen > 0f && outLen > 0f &&
            (traceDirIn[0] * outX + traceDirIn[1] * outY) / (inLen * outLen) < TURN_COS
        val paused = android.os.SystemClock.uptimeMillis() - traceEnterAt >= pauseMs
        if (traceIsStart || turned || paused) traceCommit(c)
    }

    private fun traceCommit(c: KeyView) {
        val tag = c.tag as? String ?: return
        if (tag == " ") {
            space()
        } else if (c in letterViews) {
            // letra da faixa: escreve a letra; a grade se refaz a partir dela
            typeLetter(tag)
        } else {
            traceCommitting = true
            pickPiece(c)
            traceCommitting = false
        }
        traceCommittedHere = true
        pop(c, c.width / 2f, c.height / 2f, from = 0.9f, duration = 120)
        traceBubble?.let { b ->
            b.text = "✓ " + tag.replace(' ', '␣')
            b.background = lit(ACCENT_BG, dp(14).toFloat())
            pop(b, b.width / 2f, b.height.toFloat(), from = 0.85f, duration = 120)
        }
    }

    /**
     * Balão acima do dedo: mostra o token da célula (ou a letra da faixa) sob o dedo agora.
     * Fica neutro enquanto você passa; vira azul com ✓ quando a célula é escolhida.
     */
    private fun moveTraceBubble(x: Float, y: Float) {
        val b = traceBubble ?: TextView(this).apply {
            setTextColor(FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            elevation = dp(6).toFloat()
            minWidth = dp(64)
        }.also {
            // fora do apply: lá dentro, "overlay" seria a camada interna da própria TextView
            overlay.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(52)))
            traceBubble = it
        }
        val under = traceCell
        val label = (under?.tag as? String)?.replace(' ', '␣')
        if (!traceCommittedHere) {
            b.text = label ?: ""
            b.background = lit(PREVIEW_BG, dp(14).toFloat())
        }
        b.visibility = if (b.text.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
        val o = IntArray(2)
        overlay.getLocationOnScreen(o)
        val w = if (b.width > 0) b.width else dp(80)
        b.translationX = (x - o[0] - w / 2f).coerceIn(0f, (overlay.width - w).coerceAtLeast(0).toFloat())
        b.translationY = (y - o[1] - dp(52) - dp(44)).coerceAtLeast(0f)   // acima da ponta do dedo
    }

    private fun traceTrailAdd(x: Float, y: Float) {
        val t = traceTrail ?: return
        val o = IntArray(2)
        overlay.getLocationOnScreen(o)
        t.add(x - o[0], y - o[1])
    }

    private fun traceEnd() {
        traceActive = false
        traceCell?.isPressed = false
        traceCell = null
        tracePending?.let { (cell, shown, bg) -> applyTraceCell(cell, shown, bg, animate = true) }
        tracePending = null
        traceBubble?.let { b -> b.animate().alpha(0f).setDuration(150).withEndAction { overlay.removeView(b) }.start() }
        traceBubble = null
        traceTrail?.let { t -> t.animate().alpha(0f).setDuration(200).withEndAction { overlay.removeView(t) }.start() }
        traceTrail = null
    }

    private var letterSeq = 0

    /**
     * Grade "filtrada" pela letra tocada: na hora, usa os tokens atuais que começam com a
     * letra (resposta instantânea); em seguida pede ao modelo as continuações de
     * "palavra + letra" e troca a grade por elas (o mais provável segue sob o dedo).
     * A letra sozinha sempre fica disponível numa célula.
     */
    private fun showLetterTokens(letter: String) {
        val seq = ++letterSeq
        val quick = pieces.filter { it.startsWith(letter) }.toMutableList()
        if (letter !in quick) quick.add(letter)
        pieces = quick
        pieceFixes = emptyMap()
        val p = predictor ?: return
        val before = textBefore()
        bg {
            val pr = p.predict(before + letter, 18, ALL_LETTERS)
            val toks = ArrayList<String>()
            for (pc in pr.pieces) { val t = letter + pc; if (t !in toks) toks.add(t) }
            // a letra sozinha entra depois das melhores opções (não toma o lugar sob o dedo)
            if (letter !in toks) toks.add(minOf(toks.size, 3), letter)
            // acento: o começo corrigido já inclui a letra tocada, então tira a última letra dele
            val fx = pr.fixes.entries.associate { (k, v) -> (letter + k) to v.dropLast(1) }
            main.post {
                if (seq != letterSeq || !hybridGrid) return@post
                pieces = toks.take(18)
                pieceFixes = fx
                showPieces(pieces)
                armedCell?.let { old ->
                    // o dedo ainda está descendo/deslizando: mantém o destaque na célula sob ele
                    old.isPressed = false
                    armedCell = cellAt(fingerX, fingerY)?.also { it.isPressed = true }
                }
            }
        }
    }

    /** A tecla de letra (do QWERTY do híbrido) sob este ponto da tela, se houver. */
    private fun letterKeyAt(rawX: Float, rawY: Float): KeyView? {
        val loc = IntArray(2)
        for ((k, _) in letterKeys) {
            k.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX < loc[0] + k.width && rawY >= loc[1] && rawY < loc[1] + k.height) return k
        }
        return null
    }

    /** A célula da grade sob este ponto (ou a mais próxima). */
    private fun cellAt(rawX: Float, rawY: Float): KeyView? {
        val loc = IntArray(2)
        return cellViews.minByOrNull { c ->
            c.getLocationOnScreen(loc)
            val dx = loc[0] + c.width / 2f - rawX
            val dy = loc[1] + c.height / 2f - rawY
            dx * dx + dy * dy
        }
    }

    /** A tecla sob o ponto, se estiver dentro dela (usada para os alvos do gesto armado). */
    private fun keyUnder(keys: List<KeyView>, rawX: Float, rawY: Float): KeyView? {
        val loc = IntArray(2)
        for (k in keys) {
            if (k.visibility != View.VISIBLE || k.width == 0) continue
            k.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX < loc[0] + k.width && rawY >= loc[1] && rawY < loc[1] + k.height) return k
        }
        return null
    }

    /** Alvo do gesto: uma célula, uma letra da faixa ou o botão de página (⟳). */
    private fun armedTargetAt(rawX: Float, rawY: Float): KeyView? =
        keyUnder(cellViews, rawX, rawY)
            ?: keyUnder(letterViews, rawX, rawY)
            ?: pageButton?.let { keyUnder(listOf(it), rawX, rawY) }

    private var armedDownAt = 0L
    private var armedLetter: String? = null
    /** Preferência: toque rápido escreve o token mais provável (como antes) em vez da letra. */
    private var autoToken = true
    private var armedMoved = false
    private var armedStartX = 0f
    private var armedStartY = 0f

    /**
     * "Grade nasce no toque": desceu o dedo numa letra com o QWERTY armado ->
     * a grade aparece com o token mais provável exatamente sob o dedo.
     * Onde o dedo SOLTAR decide o que acontece:
     *  - toque sem arrastar: escreve a letra tocada (nunca um token que ainda não apareceu);
     *  - arrastou até uma célula: escreve aquele token;
     *  - numa letra da faixa: escreve a letra;
     *  - no ⟳: próxima página;
     *  - segurou parado ~½ s, ou soltou fora de tudo: só deixa a grade aberta.
     */
    private fun onArmedTouch(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fingerX = ev.rawX; fingerY = ev.rawY
                armedStartX = ev.rawX; armedStartY = ev.rawY
                armedDownAt = ev.eventTime
                armedMoved = false
                // a letra em que o dedo encostou vale: a grade nasce só com tokens que começam com ela
                val touched = letterKeyAt(ev.rawX, ev.rawY)
                val letter = letterKeys.firstOrNull { it.first === touched }?.second
                armedLetter = letter
                if (letter != null) showLetterTokens(letter)
                setArmed(false)
                hybridGrid = true
                hideOverlay()
                showHybrid(keepPieces = true)
                armedCell = cellAt(ev.rawX, ev.rawY)?.also { it.isPressed = true; tap(it) }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!armedMoved && abs(ev.rawX - armedStartX) + abs(ev.rawY - armedStartY) > dp(12)) armedMoved = true
                if (!armedMoved) return
                val t = armedTargetAt(ev.rawX, ev.rawY)
                if (t !== armedCell) {
                    armedCell?.isPressed = false
                    t?.isPressed = true
                    armedCell = t
                }
            }
            MotionEvent.ACTION_UP -> {
                val t = armedCell
                t?.isPressed = false
                armedCell = null
                val held = !armedMoved && ev.eventTime - armedDownAt > ARMED_HOLD_MS
                val letter = armedLetter
                armedLetter = null
                when {
                    held -> Unit                                      // só abre a grade
                    !armedMoved && letter != null && !autoToken -> {
                        // toque sem arrastar: a grade nasceu sob o dedo e você não viu o token,
                        // então vale a letra; a grade fica aberta para o próximo toque
                        ++letterSeq
                        typeChar(letter)
                    }
                    t == null -> Unit
                    t === pageButton -> changePage(1)
                    t in letterViews -> (t.tag as? String)?.let { typeLetter(it) }
                    t in cellViews -> pickPiece(t)
                }
            }
            MotionEvent.ACTION_CANCEL -> { armedCell?.isPressed = false; armedCell = null }
        }
    }

    /** Alterna QWERTY/grade do híbrido sem recriar nada (só visibilidade + fade curto). */
    private fun showHybrid(keepPieces: Boolean = false) {
        val q = hybridQwerty
        val g = hybridGridView
        if (q == null || g == null) { buildBody(); return }
        val (show, hide) = if (hybridGrid) g to q else q to g
        hide.animate().cancel()
        hide.visibility = View.INVISIBLE
        show.visibility = View.VISIBLE
        animateIn(show, dy = 0f, duration = 90)
        if (hybridGrid && keepPieces) {
            showPieces(pieces)   // tokens já prontos: o mais provável vai para baixo do dedo
        } else if (hybridGrid) {
            // não mostra tokens da palavra anterior: a previsão nova chega em seguida
            pieces = emptyList()
            letters = emptyList()
            showPieces(pieces)
        }
    }

    /**
     * Em que células vão os tokens, do mais provável ao menos.
     * Modo grade: centro, bordas, cantos (posições estáveis).
     * Híbrido: o mais provável fica na célula mais perto do dedo, e os seguintes ao redor,
     * para confirmar sem mover a mão (Lei de Fitts).
     */
    private fun cellOrder(): IntArray {
        if (mode != Mode.HIBRIDO || fingerX < 0f || cellViews.size < 9) return GRID_ORDER
        val loc = IntArray(2)
        val dist = cellViews.mapIndexed { i, c ->
            c.getLocationOnScreen(loc)
            if (c.width == 0) return GRID_ORDER   // ainda sem layout
            val dx = loc[0] + c.width / 2f - fingerX
            val dy = loc[1] + c.height / 2f - fingerY
            i to (dx * dx + dy * dy)
        }
        return dist.sortedBy { it.second }.map { it.first }.toIntArray()
    }

    private fun setMode(m: Mode) {
        traceEnd()
        gridArmed = false
        hybridGrid = false
        forceLetters = false
        mode = m
        prefs.edit().putString(KEY_MODE, m.name).apply()   // fica salvo para a próxima vez
        layer = Layer.LETTERS
        hideOverlay()
        buildBody()
        body.getChildAt(0)?.let { animateIn(it, dy = dp(14).toFloat(), duration = 180) }
        refresh()
    }

    /** Token escolhido e apagado: o modelo aprende que ali ele foi um erro. */
    private fun rejectPiece(contextBefore: String, piece: String) {
        if (!learningEnabled) return
        val p = predictor ?: return
        bg { try { p.learnRejection(contextBefore, piece) } catch (_: Exception) {} }
    }

    /** Aprende qual token/letra você escolheu neste ponto da palavra (vale para a grade e a faixa). */
    private fun learnChoice(before: String, choice: String) {
        if (!learningEnabled) return
        val p = predictor ?: return
        bg { try { p.learnPiece(before, choice) } catch (_: Exception) {} }
    }

    /** Aprende a última palavra concluída (com a anterior como contexto). */
    private fun learnFrom(text: String) {
        if (!learningEnabled) return
        val p = predictor ?: return
        bg {
            try {
                p.learnCompleted(text, USER_WEIGHT)   // vai para o banco com as 3 palavras anteriores
                p.warmUp()
            } catch (_: Exception) {}
        }
    }

    // ---------------------------------------------------------------- faixa de frases (modelo)

    private fun phraseDir() = File(filesDir, PHRASE_DIR)

    /** Carrega (ou solta) o modelo de frases conforme a configuração e o último modelo importado. */
    private fun ensurePhraseModel() {
        val on = phrasesOn
        val stamp = prefs.getLong(Prefs.PHRASE_MODEL, 0L)
        try {
            phraseExec.execute {
                if (!on || !dev.trechos.phrase.PhraseModel.isInstalled(phraseDir())) {
                    phraseModel?.close(); phraseModel = null; phraseStamp = -1L
                    return@execute
                }
                if (phraseModel != null && phraseStamp == stamp) return@execute
                phraseModel?.close(); phraseModel = null
                try {
                    phraseModel = dev.trechos.phrase.PhraseModel(phraseDir())
                    phraseStamp = stamp
                } catch (t: Throwable) {
                    CrashLog.record(this, t)
                }
                main.post { schedulePhrase() }
            }
        } catch (_: Exception) {
            // fila já encerrada (serviço sendo destruído)
        }
    }

    private fun buildPhraseStrip(): LinearLayout {
        // cresce para uma segunda linha só quando a frase não cabe em uma
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(PHRASE_H)
        }
        val icon = TextView(this).apply {
            text = if (gaze != null) "◉" else "✦"
            setTextColor(ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
        }
        phraseIcon = icon
        strip.addView(icon, LinearLayout.LayoutParams(dp(40), LinearLayout.LayoutParams.MATCH_PARENT))
        val tv = TextView(this).apply {
            setTextColor(FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(0f, 1.05f)
            setPadding(0, dp(5), 0, dp(5))
        }
        // toque: aceita a próxima palavra; arrastar para a direita: a frase inteira
        var downX = 0f
        tv.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = ev.x; true }
                MotionEvent.ACTION_UP -> {
                    val dx = ev.x - downX
                    when {
                        dx > dp(48) -> { tap(v); acceptPhrase(all = true) }
                        kotlin.math.abs(dx) < dp(20) -> { tap(v); acceptPhrase(all = false) }
                    }
                    true
                }
                else -> true
            }
        }
        strip.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val cycle = TextView(this).apply {
            setTextColor(HINT_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            background = litPressable(FN_BG, dp(13).toFloat())
            visibility = View.INVISIBLE
            setOnClickListener { v ->
                if (phraseSugs.size > 1) { tap(v); phraseIdx = (phraseIdx + 1) % phraseSugs.size; renderPhrase() }
            }
        }
        strip.addView(cycle, LinearLayout.LayoutParams(dp(44), dp(26)).apply { setMargins(dp(6), 0, dp(10), 0) })
        phraseStrip = strip
        phraseText = tv
        phraseCycle = cycle
        renderPhrase()
        return strip
    }

    /** Pede uma frase nova logo depois que a digitação para um instante (cada tecla cancela a anterior). */
    private fun schedulePhrase() {
        phraseGen++
        main.removeCallbacks(phraseRunnable)
        if (phraseStrip == null) return
        main.postDelayed(phraseRunnable, PHRASE_DELAY_MS)
    }

    private fun runPhrase() {
        val strip = phraseStrip ?: return
        if (numeric || isPasswordField() || strip.visibility != View.VISIBLE) { showPhrase(emptyList()); return }
        val before = textBefore()
        val sentence = dev.trechos.phrase.PhraseAlign.currentSentence(before)
        if (sentence.isBlank()) { showPhrase(emptyList()); return }
        // contexto: a última mensagem recebida nesta conversa (notificações, só em memória)
        val msgs = ChatContext.latest(currentInputEditorInfo?.packageName)?.messages.orEmpty()
        val lastMsg = msgs.lastOrNull()?.text.orEmpty()
        // modelos novos: as 3 últimas mensagens, separadas por " / " (como no treino)
        val convo = msgs.takeLast(3).joinToString(" / ") { it.text.replace('\n', ' ') }
        val gen = phraseGen
        // as 3 palavras da barra (n-gramas): vão na entrada (se o modelo foi treinado com elas)
        // e a frase que começa por uma delas sobe
        val barWords = words.take(3)
        val bar = barWords.map { phraseKey(it) }
        try {
            phraseExec.execute {
                val m = phraseModel ?: return@execute
                val input = dev.trechos.phrase.PhraseAlign.modelInput(sentence,
                    if (m.usesConversation) convo else lastMsg, if (m.usesBar) barWords else emptyList(),
                    contextWords = if (m.usesConversation) 24 else 12)
                // pelo menos PHRASE_MIN_NEW palavras além das digitadas (a frase só acaba quando você põe o ponto);
                // o limite de pedaços cresce com o que já foi digitado (o modelo reescreve a frase inteira)
                val typedN = PHRASE_WORD.findAll(sentence).count().coerceAtMost(16)
                val cands = try {
                    m.generate(input, beams = 5, returns = 8, maxNew = (typedN * 2 + 14).coerceAtMost(44),
                        minWords = typedN + PHRASE_MIN_NEW, stop = { gen != phraseGen })
                } catch (t: Throwable) { CrashLog.record(this, t); emptyList() }
                if (gen != phraseGen) return@execute
                // reordena pelo SEU histórico: sobe a frase com as palavras e sequências que você usa
                val p = predictor
                val all = dev.trechos.phrase.PhraseAlign.suggestions(sentence, cands, 8)
                    .map { noFinalPeriod(it) }.filter { it.newWords.isNotEmpty() }
                val sugs = if (p == null) all.take(3) else all.withIndex().sortedByDescending { (rank, s) ->
                    val start = if (s.completes) before.trimEnd { !it.isWhitespace() } else "$before "
                    val fit = try { p.personalFit(start, s.newWords) } catch (_: Exception) { 0f }
                    val hit = s.newWords.firstOrNull()?.let { bar.indexOf(phraseKey(it)) } ?: -1
                    val barBonus = if (hit < 0) 0f else PHRASE_BAR - 0.25f * hit
                    -rank + PHRASE_PERSONAL * fit + barBonus
                }.map { it.value }.take(3)
                main.post { if (gen == phraseGen) showPhrase(sugs) }
            }
        } catch (_: Exception) {}
    }

    /** Sem o ponto final: quem encerra a frase é você ("?" e "!" ficam). */
    private fun noFinalPeriod(s: dev.trechos.phrase.PhraseAlign.Suggestion): dev.trechos.phrase.PhraseAlign.Suggestion {
        val last = s.words.lastOrNull() ?: return s
        if (s.words.size <= s.firstNew || !last.endsWith(".") || last.endsWith("..")) return s
        val cut = last.trimEnd('.')
        return s.copy(words = if (cut.isEmpty()) s.words.dropLast(1) else s.words.dropLast(1) + cut)
    }

    /** Palavra comparável: minúscula, sem acento e sem pontuação. */
    private fun phraseKey(w: String): String =
        java.text.Normalizer.normalize(w.lowercase(), java.text.Normalizer.Form.NFD).filter { it.isLetterOrDigit() }

    private fun showPhrase(sugs: List<dev.trechos.phrase.PhraseAlign.Suggestion>) {
        phraseSugs = sugs
        // com o olhar, a frase escolhida é a do lado para onde você está olhando
        phraseIdx = if (gaze != null && gazeZone in sugs.indices) gazeZone else 0
        renderPhrase()
    }

    // ---------------------------------------------------------------- olhar (experimento)

    /** Liga a câmera do olhar se tudo permite (faixa visível, calibrado, campo comum); senão desliga. */
    private fun updateGaze() {
        val cal = dev.trechos.gaze.GazeCore.loadCalibration(prefs)
        val want = gazeOn && !gazeFailed && cal != null && phraseStrip?.visibility == View.VISIBLE &&
            !numeric && !plainField() &&
            checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!want || cal == null) { stopGaze(); return }
        if (gaze != null) return
        gazeZone = -1
        gaze = dev.trechos.gaze.GazeTracker(this, cal,
            onZone = { z -> onGazeZone(z) },
            onLongBlink = { onGazeBlink() },
            onError = { m -> onGazeError(m) }).also { it.start() }
        phraseIcon?.text = "◉"
    }

    private fun stopGaze() {
        gaze?.stop()
        gaze = null
        gazeZone = -1
        phraseIcon?.text = "✦"
    }

    private fun onGazeZone(z: Int) {
        gazeZone = z
        if (z in phraseSugs.indices && z != phraseIdx) { phraseIdx = z; renderPhrase() }
    }

    private fun onGazeBlink() {
        val tv = phraseText ?: return
        if (phraseStrip?.visibility != View.VISIBLE || phraseSugs.isEmpty()) return
        tap(tv)
        acceptPhrase(all = true)
    }

    private fun onGazeError(msg: String) {
        // não fica tentando de novo a cada tecla: só depois de mexer na opção
        gazeFailed = true
        stopGaze()
        phraseText?.text = "Olhar: $msg"
        CrashLog.record(this, RuntimeException("olhar: $msg"))
    }

    /** Palavras novas da sugestão, com os marcadores resolvidos (<link> = link copiado); para no que não dá para preencher. */
    private fun phraseNewWords(s: dev.trechos.phrase.PhraseAlign.Suggestion): List<String> {
        val out = ArrayList<String>()
        for (w in s.newWords) {
            val m = PHRASE_MARKER.matchEntire(w)
            if (m == null) { out.add(w); continue }
            val fill = when (m.groupValues[1]) {
                "link" -> lastClipText?.trim()?.takeIf { it.startsWith("http") && ' ' !in it }
                else -> null
            } ?: break
            out.add(fill + m.groupValues[2])
        }
        return out
    }

    private fun renderPhrase() {
        val tv = phraseText ?: return
        val s = phraseSugs.getOrNull(phraseIdx)
        val news = s?.let { phraseNewWords(it) }.orEmpty()
        if (s == null || news.isEmpty()) {
            tv.text = ""
            phraseCycle?.visibility = View.INVISIBLE
            return
        }
        val sb = android.text.SpannableStringBuilder()
        // o que você já escreveu, apagado (na forma do modelo: mostra se ele entendeu a abreviação)
        // (só as últimas palavras: o espaço fica para o que é novo)
        val doneWords = s.words.take(s.firstNew)
        val done = (if (doneWords.size > PHRASE_DONE_SHOWN) listOf("…") else emptyList<String>())
            .plus(doneWords.takeLast(PHRASE_DONE_SHOWN)).joinToString(" ")
        if (done.isNotEmpty()) {
            sb.append(done).append(' ')
            sb.setSpan(android.text.style.ForegroundColorSpan(HINT_FG), 0, done.length, 0)
        }
        // a próxima palavra (a que um toque aceita) em negrito
        val start = sb.length
        sb.append(news[0])
        sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, sb.length, 0)
        if (news.size > 1) sb.append(' ').append(news.drop(1).joinToString(" "))
        tv.text = sb
        phraseCycle?.apply {
            visibility = if (phraseSugs.size > 1) View.VISIBLE else View.INVISIBLE
            text = "${phraseIdx + 1}/${phraseSugs.size}"
        }
    }

    /** Escreve a próxima palavra da frase sugerida (ou a frase inteira). */
    private fun acceptPhrase(all: Boolean) {
        val s = phraseSugs.getOrNull(phraseIdx) ?: return
        val news = phraseNewWords(s)
        if (news.isEmpty()) return
        val ic = currentInputConnection ?: return
        val before = textBefore()
        val take = if (all) news else news.take(1)
        val text = take.joinToString(" ")
        track(Telemetry.PHRASE, text.length + 1)
        ic.beginBatchEdit()
        var base = before
        if (s.completes) {
            // a palavra em andamento ("qu", "hj") é trocada pela da frase ("quase", "hoje")
            var i = before.length
            while (i > 0 && !before[i - 1].isWhitespace()) i--
            ic.deleteSurroundingText(before.length - i, 0)
            base = before.substring(0, i)
        } else if (before.isNotEmpty() && !before.last().isWhitespace()) {
            commit(" ")
            base = "$before "
        }
        commit("$text ")
        ic.endBatchEdit()
        learnFrom(base + text + " ")
        pieceStack.clear()
        lastAutoSpace = true
        // mostra já o resto da frase (o modelo confirma em seguida, com o texto novo)
        val left = s.newWords.size - take.size
        phraseSugs = if (left > 0 && !all) listOf(s.copy(firstNew = s.firstNew + take.size, completes = false)) else emptyList()
        phraseIdx = 0
        renderPhrase()
    }

    // ---------------------------------------------------------------- barra de cima

    private fun buildBar(): LinearLayout {
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // botão que abre o painel de emojis, prints e copiados
        bar.addView(kv(bg = 0, iconRes = R.drawable.ic_smiley) { openClipboard() },
            LinearLayout.LayoutParams(dp(52), dp(BAR_H - 6)).apply { setMargins(dp(4), dp(3), 0, dp(3)) })

        val center = FrameLayout(this)
        suggestionsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        wordViews.clear()
        repeat(3) { i ->
            // fio fino entre as sugestões, como nos teclados do iOS
            if (i > 0) suggestionsRow.addView(View(this).apply { setBackgroundColor(DIVIDER) },
                LinearLayout.LayoutParams(dp(1), dp(20)).apply { gravity = Gravity.CENTER_VERTICAL })
            val w = kv(bg = 0, sp = 17f) { pickWord(i) }
            wordViews.add(w)
            suggestionsRow.addView(w, LinearLayout.LayoutParams(0, dp(BAR_H - 8), 1f).apply { setMargins(dp(2), dp(4), dp(2), dp(4)) })
        }
        center.addView(suggestionsRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // chip "Colar" para o que acabou de ser copiado
        chip = TextView(this).apply {
            setTextColor(FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(220)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(16), 0)
            compoundDrawablePadding = dp(8)
            background = lit(CHIP_BG, dp(18).toFloat())
            val ic = getDrawable(R.drawable.ic_clipboard)!!.mutate().apply { setTint(ACCENT); setBounds(0, 0, dp(18), dp(18)) }
            setCompoundDrawables(ic, null, null, null)
            visibility = View.GONE
            setOnClickListener { v ->
                tap(v)
                lastClipText?.let { paste(it) }
            }
        }
        center.addView(chip, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(38), Gravity.CENTER))
        bar.addView(center, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))

        bar.addView(kv(bg = 0, iconRes = R.drawable.ic_more) { showMenu() },
            LinearLayout.LayoutParams(dp(52), dp(BAR_H - 6)).apply { setMargins(0, dp(3), dp(4), dp(3)) })
        return bar
    }

    /** Barra do painel: voltar ao teclado, abas (Emojis, Prints, Copiados) e a lixeira dos copiados. */
    private fun buildClipBar(): LinearLayout {
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(kv(bg = 0, iconRes = R.drawable.ic_keyboard) { closeClipboard() },
            LinearLayout.LayoutParams(dp(52), dp(BAR_H - 6)).apply { setMargins(dp(4), dp(3), 0, dp(3)) })
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        tabViews.clear()
        for ((tab, label) in listOf(PanelTab.EMOJI to "Emojis", PanelTab.PRINTS to "Prints", PanelTab.COPIED to "Copiados")) {
            val t = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { v -> tap(v); panelTab = tab; showClipPanel(animated = true) }
            }
            tabViews[tab] = t
            tabs.addView(t, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        bar.addView(tabs, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        // lixeira: apaga tudo o que não está fixado (só na aba Copiados)
        val trash = kv(bg = 0, iconRes = R.drawable.ic_delete) {
            clipStore.clearUnpinned()
            showClipPanel()
        }
        trashButton = trash
        bar.addView(trash, LinearLayout.LayoutParams(dp(52), dp(BAR_H - 6)).apply { setMargins(0, dp(3), dp(4), dp(3)) })
        return bar
    }

    private fun updateTabs() {
        for ((tab, v) in tabViews) {
            val on = tab == panelTab
            v.setTextColor(if (on) Color.WHITE else HINT_FG)
            v.background = if (on) lit(ACCENT_BG, dp(17).toFloat()) else null
        }
        trashButton?.visibility = if (panelTab == PanelTab.COPIED) View.VISIBLE else View.INVISIBLE
    }

    /** Mostra o chip "Colar" (se houver algo recém-copiado) ou as palavras sugeridas. */
    private fun updateBar() {
        if (!::chip.isInitialized) return
        val text = lastClipText
        val fresh = text != null && !chipUsed && System.currentTimeMillis() - lastClipAt < CHIP_MS && !numeric
        if (fresh) {
            chip.text = text!!.replace('\n', ' ')
            chip.visibility = View.VISIBLE
            suggestionsRow.visibility = View.INVISIBLE
        } else {
            chip.visibility = View.GONE
            suggestionsRow.visibility = View.VISIBLE
        }
    }

    // ---------------------------------------------------------------- área de transferência

    /**
     * Texto do que foi copiado, ou "" se não for texto. Nunca lança erro: a área de
     * transferência pode estar vazia, ter uma imagem (ex.: um print) ou pertencer a
     * outro app que não deixa ler.
     */
    private fun clipText(clip: android.content.ClipData): String = try {
        if (clip.itemCount == 0) "" else {
            val item = clip.getItemAt(0)
            val direct = item?.text?.toString()
            val isText = clip.description?.let { it.hasMimeType("text/*") } == true
            (direct ?: if (isText) item?.coerceToText(this)?.toString() else null).orEmpty().trim()
        }
    } catch (_: Exception) {
        ""
    }

    private fun onClipChanged() {
        val clip = try { clipboard.primaryClip } catch (_: Exception) { null } ?: return
        val text = clipText(clip)
        if (text.isEmpty()) return
        // conteúdo marcado como sensível (ex.: senha copiada de um gerenciador) não vai para o histórico
        val sensitive = clip.description?.extras?.getBoolean(EXTRA_IS_SENSITIVE, false) == true
        if (!sensitive) clipStore.add(text)
        lastClipText = text
        lastClipAt = System.currentTimeMillis()
        chipUsed = false
        main.post { updateBar(); if (clipOpen) showClipPanel() }
        main.postDelayed({ updateBar() }, CHIP_MS + 500)
    }

    /** Ao abrir o teclado, oferece "Colar" se algo foi copiado há pouco (mesmo com o teclado fechado). */
    private fun checkRecentClip() {
        if (Build.VERSION.SDK_INT < 26) return
        val clip = try { clipboard.primaryClip } catch (_: Exception) { null } ?: return
        val stamp = try { clip.description?.timestamp } catch (_: Exception) { null } ?: return
        if (stamp == lastClipStamp) return
        lastClipStamp = stamp
        if (System.currentTimeMillis() - stamp > CHIP_MS) return
        val text = clipText(clip)
        if (text.isEmpty()) return
        val sensitive = clip.description?.extras?.getBoolean(EXTRA_IS_SENSITIVE, false) == true
        if (!sensitive) clipStore.add(text)
        lastClipText = text
        lastClipAt = stamp
        chipUsed = false
        main.postDelayed({ updateBar() }, CHIP_MS + 500)
    }

    private fun paste(text: String) {
        currentInputConnection?.commitText(text, 1)
        chipUsed = true
        pieceStack.clear()
        lastAutoSpace = false
        updateBar()
    }

    private fun openClipboard() {
        hideOverlay()
        clipOpen = true
        barNormal.visibility = View.GONE
        phraseStrip?.let { if (it.visibility == View.VISIBLE) it.visibility = View.INVISIBLE }
        barClip.visibility = View.VISIBLE
        animateIn(barClip, dy = 0f, duration = 160)
        showClipPanel(animated = true)
    }

    private fun closeClipboard() {
        clipOpen = false
        barClip.visibility = View.GONE
        barNormal.visibility = View.VISIBLE
        animateIn(barNormal, dy = 0f, duration = 160)
        buildBody()
        body.getChildAt(0)?.let { animateIn(it, dy = dp(16).toFloat(), duration = 180) }
        refresh()
    }

    private fun showClipPanel(animated: Boolean = false) {
        if (!clipOpen) return
        updateTabs()
        // mantém a altura do teclado para nada pular na tela
        val h = if (body.height > 0) body.height else dp(300)
        body.removeAllViews()
        val panel = when (panelTab) {
            PanelTab.EMOJI -> emojiPanel()
            PanelTab.PRINTS -> printsPanel(h)
            PanelTab.COPIED -> copiedPanel(h)
        }
        body.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h))
        if (animated) animateIn(panel, dy = dp(16).toFloat(), duration = 200)
    }

    // ------------------------------------------------ emojis

    private fun recentEmojis(): List<String> =
        (prefs.getString(Prefs.RECENT_EMOJIS, "") ?: "").split(' ').filter { it.isNotEmpty() }

    private fun typeEmoji(e: String) {
        commit(e)
        pieceStack.clear()
        lastAutoSpace = false
        val recent = (listOf(e) + recentEmojis().filter { it != e }).take(32)
        prefs.edit().putString(Prefs.RECENT_EMOJIS, recent.joinToString(" ")).apply()
    }

    /** Grade de emojis da categoria escolhida e, embaixo, as categorias e o apagar. */
    private fun emojiPanel(): View {
        val recent = recentEmojis()
        if (emojiCategory == -1 && recent.isEmpty()) emojiCategory = 0
        val items = if (emojiCategory == -1) recent else Emojis.CATEGORIES[emojiCategory].items
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val grid = android.widget.GridView(this).apply {
            numColumns = android.widget.GridView.AUTO_FIT
            columnWidth = dp(46)
            stretchMode = android.widget.GridView.STRETCH_COLUMN_WIDTH
            isVerticalScrollBarEnabled = false
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            adapter = object : android.widget.BaseAdapter() {
                override fun getCount() = items.size
                override fun getItem(i: Int) = items[i]
                override fun getItemId(i: Int) = i.toLong()
                override fun getView(i: Int, convert: View?, parent: android.view.ViewGroup?): View {
                    val tv = (convert as? TextView) ?: TextView(this@TrechosKeyboardService).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 27f)
                        gravity = Gravity.CENTER
                        layoutParams = android.widget.AbsListView.LayoutParams(android.widget.AbsListView.LayoutParams.MATCH_PARENT, dp(48))
                        background = pressable(0, dp(12).toFloat())
                    }
                    tv.text = items[i]
                    return tv
                }
            }
            setOnItemClickListener { _, v, i, _ -> tap(v); typeEmoji(items[i]) }
        }
        col.addView(grid, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val cats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val icons = listOf(-1 to "🕘") + Emojis.CATEGORIES.mapIndexed { i, c -> i to c.icon }
        for ((idx, icon) in icons) {
            if (idx == -1 && recent.isEmpty()) continue
            cats.addView(TextView(this).apply {
                text = icon
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                gravity = Gravity.CENTER
                alpha = if (idx == emojiCategory) 1f else 0.5f
                background = if (idx == emojiCategory) lit(KEY_BG, dp(19).toFloat()) else null
                setOnClickListener { v -> tap(v); emojiCategory = idx; showClipPanel() }
            }, LinearLayout.LayoutParams(dp(42), dp(38)).apply { setMargins(dp(1), 0, dp(1), 0) })
        }
        bottom.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(cats)
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        bottom.addView(backspaceKey(), LinearLayout.LayoutParams(dp(64), dp(44)))
        col.addView(bottom, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)))
        return col
    }

    // ------------------------------------------------ prints

    private class Shot(val id: Long, val uri: android.net.Uri, val mime: String)

    private fun hasMediaPermission(): Boolean {
        fun ok(p: String) = checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= 34 ->
                ok(android.Manifest.permission.READ_MEDIA_IMAGES) || ok(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> ok(android.Manifest.permission.READ_MEDIA_IMAGES)
            else -> ok(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    /** Os prints mais recentes do aparelho (pastas "Screenshots", de qualquer fabricante). */
    private fun queryShots(): List<Shot> {
        val out = ArrayList<Shot>()
        val base = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val col = if (Build.VERSION.SDK_INT >= 29) android.provider.MediaStore.MediaColumns.RELATIVE_PATH
            else @Suppress("DEPRECATION") android.provider.MediaStore.MediaColumns.DATA
        val proj = arrayOf(android.provider.MediaStore.MediaColumns._ID, android.provider.MediaStore.MediaColumns.MIME_TYPE)
        try {
            contentResolver.query(base, proj, "$col LIKE ?", arrayOf("%Screenshot%"),
                "${android.provider.MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext() && out.size < 60) {
                    val id = c.getLong(0)
                    out.add(Shot(id, android.content.ContentUris.withAppendedId(base, id), c.getString(1) ?: "image/png"))
                }
            }
        } catch (t: Throwable) { CrashLog.record(this, t) }
        return out
    }

    private fun loadThumb(s: Shot): android.graphics.Bitmap? = try {
        if (Build.VERSION.SDK_INT >= 29) contentResolver.loadThumbnail(s.uri, android.util.Size(360, 360), null)
        else @Suppress("DEPRECATION") android.provider.MediaStore.Images.Thumbnails.getThumbnail(
            contentResolver, s.id, android.provider.MediaStore.Images.Thumbnails.MINI_KIND, null)
    } catch (_: Throwable) { null }

    private fun panelMessage(h: Int, msg: String, button: String? = null, action: (() -> Unit)? = null): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), 0)
        }
        col.addView(TextView(this).apply {
            text = msg
            setTextColor(HINT_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
        })
        if (button != null && action != null) {
            col.addView(TextView(this).apply {
                text = button
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                setPadding(dp(22), 0, dp(22), 0)
                background = lit(ACCENT_BG, dp(22).toFloat())
                setOnClickListener { v -> tap(v); action() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(16) })
        }
        return col
    }

    /** Miniaturas dos últimos prints; tocar envia a imagem para o app (ou copia, se o campo não aceitar). */
    private fun printsPanel(h: Int): View {
        if (!hasMediaPermission()) {
            return panelMessage(h,
                "Para mostrar seus prints aqui, o Trechos precisa ver as imagens do aparelho.\nNada sai do celular.",
                "Permitir") {
                reopenPrints = true
                startActivity(Intent(this, PermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        val frame = FrameLayout(this)
        val loading = panelMessage(h, "Carregando prints…")
        frame.addView(loading)
        mediaWorker.execute {
            val shots = queryShots()
            main.post {
                if (!clipOpen || panelTab != PanelTab.PRINTS) return@post
                frame.removeAllViews()
                if (shots.isEmpty()) { frame.addView(panelMessage(h, "Nenhum print encontrado.")); return@post }
                frame.addView(shotsGrid(shots))
            }
        }
        return frame
    }

    private fun shotsGrid(shots: List<Shot>): View = android.widget.GridView(this).apply {
        numColumns = 3
        horizontalSpacing = dp(6)
        verticalSpacing = dp(6)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        clipToPadding = false
        isVerticalScrollBarEnabled = false
        selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        val cell = (resources.displayMetrics.widthPixels / 3.4f).toInt()
        adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = shots.size
            override fun getItem(i: Int) = shots[i]
            override fun getItemId(i: Int) = shots[i].id
            override fun getView(i: Int, convert: View?, parent: android.view.ViewGroup?): View {
                val s = shots[i]
                val iv = (convert as? android.widget.ImageView) ?: android.widget.ImageView(this@TrechosKeyboardService).apply {
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    layoutParams = android.widget.AbsListView.LayoutParams(android.widget.AbsListView.LayoutParams.MATCH_PARENT, cell)
                    background = rounded(KEY_BG, dp(14).toFloat())
                    clipToOutline = true
                    // contorno de luz por cima da miniatura (no fundo, a imagem o cobriria)
                    foreground = lit(Color.TRANSPARENT, dp(14).toFloat())
                }
                iv.tag = s.id
                val cached = thumbs.get(s.id)
                iv.setImageBitmap(cached)
                if (cached == null) mediaWorker.execute {
                    val bmp = loadThumb(s) ?: return@execute
                    thumbs.put(s.id, bmp)
                    main.post { if (iv.tag == s.id) iv.setImageBitmap(bmp) }
                }
                return iv
            }
        }
        setOnItemClickListener { _, v, i, _ -> tap(v); sendShot(shots[i]) }
    }

    /**
     * Envia o print para o app: copia para o cache do Trechos (o app que recebe só ganha acesso
     * a esse arquivo) e entrega pelo "commitContent". Se o campo não aceitar imagem, o print vai
     * para a área de transferência, para colar.
     */
    private fun sendShot(s: Shot) {
        mediaWorker.execute {
            val file = try {
                val dir = File(cacheDir, "prints").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val ext = when { s.mime.endsWith("jpeg") || s.mime.endsWith("jpg") -> "jpg"; s.mime.endsWith("webp") -> "webp"; else -> "png" }
                File(dir, "print-${s.id}.$ext").also { f ->
                    contentResolver.openInputStream(s.uri)?.use { input -> f.outputStream().use { input.copyTo(it) } }
                }
            } catch (t: Throwable) { CrashLog.record(this, t); null } ?: return@execute
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.arquivos", file)
            main.post { deliverImage(uri, s.mime) }
        }
    }

    private fun deliverImage(uri: android.net.Uri, mime: String) {
        val info = currentInputEditorInfo
        val ic = currentInputConnection
        if (info != null && ic != null) {
            val accepted = androidx.core.view.inputmethod.EditorInfoCompat.getContentMimeTypes(info)
                .any { android.content.ClipDescription.compareMimeTypes(mime, it) }
            if (accepted) {
                var flags = 0
                if (Build.VERSION.SDK_INT >= 25) flags = androidx.core.view.inputmethod.InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
                else grantUriPermission(info.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val content = androidx.core.view.inputmethod.InputContentInfoCompat(
                    uri, android.content.ClipDescription("Print", arrayOf(mime)), null)
                if (androidx.core.view.inputmethod.InputConnectionCompat.commitContent(ic, info, content, flags, null)) {
                    closeClipboard()
                    return
                }
            }
        }
        try {
            clipboard.setPrimaryClip(android.content.ClipData.newUri(contentResolver, "Print", uri))
            android.widget.Toast.makeText(this, "Este campo não recebe imagem direto. O print foi copiado: segure o campo e toque em Colar.",
                android.widget.Toast.LENGTH_LONG).show()
        } catch (t: Throwable) { CrashLog.record(this, t) }
    }

    // ------------------------------------------------ copiados

    private fun copiedPanel(h: Int): View {
        clipStore.prune()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(2), 0, dp(2)) }
        val items = clipStore.items
        if (items.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Nada copiado ainda.\nO que você copiar aparece aqui por 1 hora."
                setTextColor(HINT_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h - dp(8)))
        } else {
            for (rowItems in items.chunked(2)) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (item in rowItems) row.addView(clipCard(item), LinearLayout.LayoutParams(0, dp(92), 1f).cardMargins())
                if (rowItems.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, dp(92), 1f).cardMargins())
                list.addView(row)
            }
            list.addView(TextView(this).apply {
                text = "Toque para colar · segure para fixar"
                setTextColor(HINT_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
            })
        }
        return ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(list) }
    }

    private fun clipCard(item: ClipStore.Item): TextView = TextView(this).apply {
        text = item.text
        setTextColor(FG)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        maxLines = 4
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(12), dp(10), dp(10), dp(10))
        background = litPressable(KEY_BG)
        if (item.pinned) {
            val pin = getDrawable(R.drawable.ic_pin)!!.mutate().apply { setTint(ACCENT); setBounds(0, 0, dp(16), dp(16)) }
            setCompoundDrawables(null, null, pin, null)
            compoundDrawablePadding = dp(6)
        }
        setOnClickListener { v ->
            tap(v)
            paste(item.text)
            closeClipboard()
        }
        setOnLongClickListener { v ->
            tap(v)
            clipStore.togglePin(item)
            showClipPanel()
            true
        }
    }

    // ---------------------------------------------------------------- menu ⋯

    private fun showMenu() {
        hideOverlay()
        val scrim = View(this).apply {
            isClickable = true
            setBackgroundColor(Color.parseColor("#33000000"))
            alpha = 0f
            setOnClickListener { closeMenuAnimated() }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = lit(MENU_BG, dp(16).toFloat())
            elevation = dp(6).toFloat()
            setPadding(0, dp(6), 0, dp(6))
        }
        fun item(label: String, iconRes: Int, action: () -> Unit) {
            panel.addView(TextView(this).apply {
                text = label
                setTextColor(FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), 0, dp(18), 0)
                compoundDrawablePadding = dp(14)
                val ic = getDrawable(iconRes)!!.mutate().apply { setTint(FG); setBounds(0, 0, dp(22), dp(22)) }
                setCompoundDrawables(ic, null, null, null)
                background = pressable(0, 0f)
                setOnClickListener { v -> tap(v); closeMenuAnimated(); action() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50)))
        }
        item("Emojis, prints e copiados", R.drawable.ic_smiley) { openClipboard() }
        if (mode != Mode.QWERTY) item("Teclado QWERTY", R.drawable.ic_keyboard) { setMode(Mode.QWERTY) }
        if (mode != Mode.HIBRIDO) item("Híbrido: letra + trechos", R.drawable.ic_rows) { setMode(Mode.HIBRIDO) }
        if (mode != Mode.TRACO) item("Traço: tokens num gesto só", R.drawable.ic_dots_six) { setMode(Mode.TRACO) }
        item("Métricas", R.drawable.ic_chart) {
            startActivity(Intent(this, dev.trechos.settings.SettingsActivity::class.java)
                .putExtra(dev.trechos.settings.SettingsActivity.EXTRA_TAB, "METRICS")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        item("Configurações", R.drawable.ic_settings) {
            startActivity(Intent(this, dev.trechos.settings.SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        overlay.addView(scrim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val bar = posInOverlay(barNormal)
        overlay.addView(panel, FrameLayout.LayoutParams(dp(250), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = bar[1] + barNormal.height + dp(2)
            rightMargin = maxOf(dp(8), overlay.width - (bar[0] + barNormal.width) + dp(8))
        })
        menuViews = listOf(scrim, panel)
        if (root.floating) root.requestLayout()   // menu aberto: a tela toda passa a captar o toque de fechar
        scrim.animate().alpha(1f).setDuration(160).start()
        panel.alpha = 0f
        panel.translationY = -dp(10).toFloat()
        panel.scaleY = 0.94f
        panel.pivotY = 0f
        panel.animate().alpha(1f).translationY(0f).scaleY(1f).setDuration(180).setInterpolator(decel).start()
    }

    // ---------------------------------------------------------------- prévia e popup de acentos

    private fun posInOverlay(v: View): IntArray {
        val a = IntArray(2)
        val b = IntArray(2)
        v.getLocationOnScreen(a)
        overlay.getLocationOnScreen(b)
        return intArrayOf(a[0] - b[0], a[1] - b[1])
    }

    /**
     * Balão de prévia: uma única View, criada uma vez e só reposicionada
     * (translation) a cada toque. Assim tocar uma tecla não refaz o layout do teclado.
     */
    private fun showPreview(k: KeyView, text: String) {
        if (!previewOn) return
        val pos = posInOverlay(k)
        val keyW = (k.width * (1f - k.extraLeft - k.extraRight)).toInt()
        val keyLeft = pos[0] + (k.width * k.extraLeft).toInt()
        val w = keyW + dp(8)
        val h = (k.height * 1.4f).toInt()
        val tv = preview ?: TextView(this).apply {
            setTextColor(FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            gravity = Gravity.CENTER
            background = lit(PREVIEW_BG, dp(14).toFloat())
            elevation = dp(4).toFloat()
        }.also {
            // fora do apply: lá dentro, "overlay" seria a camada interna da própria TextView
            overlay.addView(it, FrameLayout.LayoutParams(w, h))
            preview = it
        }
        val lp = tv.layoutParams
        if (lp.width != w || lp.height != h) { lp.width = w; lp.height = h; tv.layoutParams = lp }
        tv.text = text
        tv.translationX = (keyLeft + keyW / 2 - w / 2).coerceIn(0, maxOf(0, overlay.width - w)).toFloat()
        tv.translationY = maxOf(0, pos[1] - h + (k.height * 0.2f).toInt()).toFloat()
        tv.animate().cancel()
        tv.visibility = View.VISIBLE
        pop(tv, w / 2f, h.toFloat(), from = 0.8f, duration = 70)
    }

    private fun hidePreview() {
        preview?.visibility = View.INVISIBLE
    }

    /** Popup como o do Samsung: a opção padrão (destacada) fica na fileira de baixo, à esquerda. */
    private fun showAccents(k: KeyView, options: List<String>) {
        hideAccents()
        if (options.isEmpty()) return
        val shown = options.map { if (shift != Shift.OFF) it.uppercase() else it }
        val perRow = if (shown.size <= 6) shown.size else (shown.size + 1) / 2
        val rows = if (shown.size <= 6) 1 else 2
        val cellW = k.width
        val cellH = (k.height * 0.95f).toInt()
        val pad = dp(5)
        val panelW = perRow * cellW + 2 * pad
        val panelH = rows * cellH + 2 * pad
        val pos = posInOverlay(k)
        val left = (pos[0] - pad).coerceIn(0, maxOf(0, overlay.width - panelW))
        val top = maxOf(0, pos[1] - panelH - dp(2))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = lit(MENU_BG, dp(14).toFloat())
            elevation = dp(6).toFloat()
            setPadding(pad, pad, pad, pad)
        }
        val cells = ArrayList<TextView>()
        val centers = ArrayList<Pair<Float, Float>>()
        val rowLists = if (rows == 1) listOf(shown) else listOf(shown.drop(perRow), shown.take(perRow))
        val cellOf = HashMap<Int, TextView>()
        for ((r, list) in rowLists.withIndex()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((c, opt) in list.withIndex()) {
                val tv = TextView(this).apply {
                    text = opt
                    setTextColor(FG)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                    gravity = Gravity.CENTER
                }
                row.addView(tv, LinearLayout.LayoutParams(cellW, cellH))
                // índice da opção: a fileira de baixo guarda as primeiras
                val index = if (rows == 1 || r == 1) c else perRow + c
                cellOf[index] = tv
            }
            panel.addView(row)
        }
        for (i in shown.indices) {
            val tv = cellOf[i] ?: continue
            cells.add(tv)
            val r = if (rows == 1 || i < perRow) rows - 1 else 0
            val c = if (rows == 1 || i < perRow) i else i - perRow
            centers.add((left + pad + c * cellW + cellW / 2f) to (top + pad + r * cellH + cellH / 2f))
        }
        overlay.addView(panel, FrameLayout.LayoutParams(panelW, panelH).apply { leftMargin = left; topMargin = top })
        accentPanel = panel
        pop(panel, (pos[0] - left + k.width / 2).toFloat(), panelH.toFloat(), from = 0.9f, duration = 120)
        accentCells = cells
        accentCenters = centers
        accentOptions = shown
        selectAccent(0)
    }

    private fun selectAccent(i: Int) {
        accentSel = i
        accentCells.forEachIndexed { j, tv ->
            tv.background = if (j == i) rounded(ACCENT_BG, dp(10).toFloat()) else null
        }
    }

    private fun moveAccent(rawX: Float, rawY: Float) {
        if (accentCenters.isEmpty()) return
        val b = IntArray(2)
        overlay.getLocationOnScreen(b)
        val x = rawX - b[0]
        val y = rawY - b[1]
        var best = 0
        var bestD = Float.MAX_VALUE
        accentCenters.forEachIndexed { i, (cx, cy) ->
            val d = (x - cx) * (x - cx) + 0.5f * (y - cy) * (y - cy)
            if (d < bestD) { bestD = d; best = i }
        }
        if (best != accentSel) {
            selectAccent(best)
            if (haptic) accentCells.getOrNull(best)?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun hideAccents() {
        accentPanel?.let { overlay.removeView(it) }
        accentPanel = null
        accentCells = emptyList()
        accentCenters = emptyList()
        accentOptions = emptyList()
    }

    /** Fecha o menu ⋯ com animação (o painel sobe e some) e só então o remove. */
    private fun closeMenuAnimated() {
        val views = menuViews
        if (views.isEmpty()) return
        menuViews = emptyList()
        if (root.floating) root.requestLayout()
        val (scrim, panel) = views
        scrim.animate().alpha(0f).setDuration(120).start()
        panel.animate().alpha(0f).translationY(-dp(8).toFloat()).setDuration(120)
            .withEndAction { overlay.removeView(scrim); overlay.removeView(panel) }.start()
    }

    private fun hideOverlay() {
        if (!::overlay.isInitialized) return
        hidePreview()
        hideAccents()
        if (menuViews.isNotEmpty()) {
            menuViews.forEach { overlay.removeView(it) }
            menuViews = emptyList()
            if (root.floating) root.requestLayout()
        }
    }

    /** Troca a página da grade (+1 próxima, -1 anterior), com as células deslizando. */
    private fun changePage(dir: Int) {
        val pages = maxOf(1, (pieces.size + 8) / 9)
        if (pages < 2) return
        page = (page + dir + pages) % pages
        showPieces(pieces)
        val dx = dp(36).toFloat() * dir
        for (c in cellViews) {
            c.translationX = dx
            c.alpha = 0f
            c.animate().translationX(0f).alpha(1f).setDuration(170).setInterpolator(decel).start()
        }
    }

    // ---------------------------------------------------------------- animações

    private val decel = android.view.animation.DecelerateInterpolator(1.6f)

    /** Entra com fade, subindo [dy] px; [delay] permite efeito cascata. */
    private fun animateIn(v: View, dy: Float = dp(12).toFloat(), duration: Long = 200, delay: Long = 0) {
        v.alpha = 0f
        v.translationY = dy
        v.animate().alpha(1f).translationY(0f).setDuration(duration).setStartDelay(delay)
            .setInterpolator(decel).start()
    }

    /** "Pop": cresce a partir de [pivotX],[pivotY] (em px dentro da View). */
    private fun pop(v: View, pivotX: Float, pivotY: Float, from: Float = 0.85f, duration: Long = 110) {
        v.pivotX = pivotX
        v.pivotY = pivotY
        v.scaleX = from; v.scaleY = from; v.alpha = 0f
        v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(duration).setInterpolator(decel).start()
    }

    // ---------------------------------------------------------------- layout

    private fun buildBody() {
        if (!::body.isInitialized) return
        body.removeAllViews()
        lettersScroll = null
        cellViews.clear()
        letterViews.clear()
        letterKeys.clear()
        spaceViews.clear()
        shiftView = null
        pageButton = null
        barNormal.visibility = if (numeric || clipOpen) View.GONE else View.VISIBLE
        phraseStrip?.visibility = when {
            numeric || mode == Mode.TRACO -> View.GONE
            clipOpen -> View.INVISIBLE   // mantém a altura com o painel aberto
            else -> View.VISIBLE
        }
        hybridQwerty = null
        hybridGridView = null
        traceLetterKeys.clear()
        traceLettersBlock = null
        gestureLayers.clear()
        gridSpaceKey = null
        gridBackKey = null
        gridArmed = false   // teclas novas nascem normais; o refresh arma de novo se for o caso
        when {
            numeric -> body.addView(buildNumpad())      // campo de número: teclado numérico, sem mudar o modo salvo
            mode == Mode.HIBRIDO -> {
                // os dois teclados ficam montados; a troca a cada palavra só alterna qual aparece
                val q = ArmLayout(this).apply {
                    addView(wrapGesture(buildQwerty()))
                    shouldIntercept = { ev -> gridArmed && letterKeyAt(ev.rawX, ev.rawY) != null }
                    onArmedTouch = { ev -> this@TrechosKeyboardService.onArmedTouch(ev) }
                }
                val g = buildGrid()
                body.addView(q)
                body.addView(g)
                hybridQwerty = q
                hybridGridView = g
                q.visibility = if (hybridGrid) View.INVISIBLE else View.VISIBLE
                g.visibility = if (hybridGrid) View.VISIBLE else View.INVISIBLE
            }
            mode == Mode.TRACO -> body.addView(buildTrace())
            gridShown -> body.addView(buildGrid())
            else -> body.addView(wrapGesture(buildQwerty()))
        }
        showPieces(pieces)
        updateBar()
    }

    /** Teclado numérico grande, como o dos campos de número do sistema. */
    private fun buildNumpad(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, 0) }
        val info = currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val enterLabel = when (action) {
            EditorInfo.IME_ACTION_GO -> "Ir"
            EditorInfo.IME_ACTION_SEARCH -> "Buscar"
            EditorInfo.IME_ACTION_SEND -> "Enviar"
            EditorInfo.IME_ACTION_NEXT -> "Próx."
            EditorInfo.IME_ACTION_DONE -> "OK"
            else -> ""
        }
        val rows = listOf(
            listOf("1", "2", "3", "⌫"),
            listOf("4", "5", "6", "↵"),
            listOf("7", "8", "9", if (phone) "+" else "."),
            listOf(if (phone) "*" else "-", "0", if (phone) "#" else " ", if (phone) " " else ","),
        )
        for (labels in rows) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (label in labels) {
                val v = when (label) {
                    "⌫" -> kv(bg = FN_BG, iconRes = R.drawable.ic_backspace).also { repeating(it) { backspace() } }
                    "↵" -> (if (enterLabel.isEmpty()) kv(bg = FN_BG, iconRes = R.drawable.ic_enter) { enter() }
                            else kv(enterLabel, FN_BG, 18f) { enter() }).also { it.fg = ACCENT }
                    " " -> kv(if (phone) "␣" else "", FN_BG, 20f) { commit(" ") }
                    else -> kv(label, if (label[0].isDigit()) KEY_BG else FN_BG, 26f) { commit(label) }
                }
                row.addView(v, LinearLayout.LayoutParams(0, kh(66), 1f).margins())
            }
            col.addView(row)
        }
        return col
    }

    /**
     * Traço em duas camadas:
     *  - em cima, letras FIXAS em 2 fileiras (as fileiras de cima e do meio do QWERTY no lugar
     *    de sempre; z x c / v b n m à direita). Deslizar desenha a palavra (como o swipe);
     *    tocar escreve a letra. As letras mais prováveis ficam destacadas, sem mudar de lugar.
     *  - embaixo, 7 tokens (atalhos da previsão) e o ␣ fixo no canto.
     * Um gesto pode ir das letras aos tokens e voltar, sem levantar o dedo.
     */
    private fun buildTrace(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val area = SwipeLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            capture = { ev -> traceLetterAt(ev.rawX, ev.rawY) != null || keyUnder(cellViews, ev.rawX, ev.rawY) != null }
            onCaptured = { ev -> onTrace2Touch(ev) }
        }
        val letters = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((ri, row) in TRACE_ROWS.withIndex()) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((ci, ch) in row.withIndex()) {
                val base = ch.toString()
                val k = kv(base, KEY_BG, 19f)
                k.insetX = dp(2).toFloat()
                traceLetterKeys.add(k to base)
                // pequeno respiro entre o bloco principal e as letras da 3ª fileira do QWERTY
                val lp = LinearLayout.LayoutParams(0, kh(46), 1f)
                if (ci == TRACE_SPLIT[ri]) lp.leftMargin = dp(6)
                r.addView(k, lp)
            }
            letters.addView(r)
        }
        area.addView(letters)
        traceLettersBlock = letters
        for (r in 0 until 2) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 4) {
                val cell = kv(bg = CELL_BG, sp = 21f, bold = true) { v -> pickPiece(v) }
                cell.pressedBg = CELL_PRESSED
                cellViews.add(cell)
                row.addView(cell, LinearLayout.LayoutParams(0, kh(60), 1f).margins())
            }
            val side = if (r == 0) kv(bg = FN_BG, iconRes = R.drawable.ic_backspace).also { repeating(it) { backspace() }; gridBackKey = it }
                else enterKey()
            row.addView(side, LinearLayout.LayoutParams(0, kh(60), 0.8f).margins())
            area.addView(row)
        }
        col.addView(area)
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bottom.addView(kv("ABC", FN_BG, 17f) { setMode(Mode.QWERTY) }, keyParams(1.25f))
        bottom.addView(kv(",", FN_BG, 22f) { punct(",") }, keyParams(0.9f))
        bottom.addView(spaceKey().also { gridSpaceKey = it }, keyParams(3.2f))
        bottom.addView(kv(".", FN_BG, 22f) { punct(".") }, keyParams(0.9f))
        bottom.addView(kv("?", FN_BG, 22f) { punct("?") }, keyParams(0.9f))
        col.addView(bottom)
        return col
    }

    private fun traceLetterAt(x: Float, y: Float): KeyView? =
        keyUnder(traceLetterKeys.map { it.first }, x, y)

    /** Tokens do Traço: os 7 mais prováveis (ordem de leitura) e o ␣ fixo no último lugar. */
    private fun showTraceTokens(list: List<String>) {
        val before = textBefore()
        val toks = list.filter { it != " " }.drop(page * 7).take(7)
        cellViews.forEachIndexed { i, cell ->
            val tok = if (i == cellViews.size - 1) " " else toks.getOrNull(i)
            val shown = tok?.let { if (it == " ") " " else caseLike(before, it, wholeWord = false) }
            cell.hint = null
            if (traceActive && cell === traceCell) {
                tracePending = Triple(cell, shown, if (tok == " ") FN_BG else CELL_BG)
                return@forEachIndexed
            }
            applyTraceCell(cell, shown, if (tok == " ") FN_BG else CELL_BG, animate = traceActive)
        }
        // letras mais prováveis destacadas (sem mudar de lugar)
        val hot = letters.take(5).map { Predictor.strip(it.lowercase()) }.toSet()
        for ((k, base) in traceLetterKeys) {
            k.bg = if (base in hot) ARMED_BG else KEY_BG
            k.label = if (shift != Shift.OFF) base.uppercase() else base
            k.invalidate()
        }
    }

    private fun buildGrid(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // as 3 fileiras da grade reconhecem deslize horizontal: troca de página (além do botão ⟳)
        val rows = SwipeLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            onSwipe = { dir -> if (mode != Mode.TRACO && mode != Mode.HIBRIDO) changePage(dir) }
            capture = { ev -> (mode == Mode.TRACO || mode == Mode.HIBRIDO) && keyUnder(cellViews, ev.rawX, ev.rawY) != null }
            onCaptured = { ev -> if (mode == Mode.TRACO) onTraceTouch(ev) else onCalmTouch(ev) }
        }
        col.addView(rows)
        for (r in 0 until 3) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 3) {
                val cell = kv(bg = CELL_BG, sp = 22f, bold = true) { v -> pickPiece(v) }
                cell.pressedBg = CELL_PRESSED
                cellViews.add(cell)
                row.addView(cell, LinearLayout.LayoutParams(0, kh(gridCellH()), 1f).margins())
            }
            val side = when (r) {
                0 -> kv(bg = FN_BG, iconRes = R.drawable.ic_backspace).also { repeating(it) { backspace() }; gridBackKey = it }
                1 -> kv("⟳", FN_BG, 20f) { changePage(1) }.also { pageButton = it }
                else -> enterKey()
            }
            row.addView(side, LinearLayout.LayoutParams(0, kh(gridCellH()), 0.8f).margins())
            rows.addView(row)
        }
        // faixa de letras: TODAS as letras, da mais provável para a menos provável.
        // Desliza para o lado; as bordas esmaecem e a barrinha embaixo mostra onde você está.
        val cellW = (boardWidth() / 7.5f).toInt()
        val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        repeat(ALL_LETTERS.length) {
            val k = kv(bg = KEY_BG, sp = 19f) { v -> (v.tag as? String)?.let { typeLetter(it) } }
            // Traço: o gesto pode COMEÇAR numa letra de cima e seguir pela grade sem levantar o dedo
            k.setOnTouchListener { v, ev ->
                if (mode != Mode.TRACO) return@setOnTouchListener false   // fora do Traço: toque comum
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { stripDownX = ev.rawX; stripDownY = ev.rawY; stripDecided = false }
                    MotionEvent.ACTION_MOVE -> if (!stripDecided) {
                        val dx = abs(ev.rawX - stripDownX)
                        val dy = abs(ev.rawY - stripDownY)
                        // primeiro movimento mais para baixo que para o lado: é traço; a faixa não rola
                        if (dy > dp(3) && dy >= dx) { v.parent?.requestDisallowInterceptTouchEvent(true); stripDecided = true }
                        else if (dx > dp(3)) stripDecided = true   // para o lado: deixa a faixa rolar
                    }
                }
                onTraceTouch(ev)
                true
            }
            letterViews.add(k)
            strip.addView(k, LinearLayout.LayoutParams(cellW, kh(52)))
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(36))
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(strip)
        }
        lettersScroll = scroll
        col.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, kh(52)))

        // indicador de rolagem: trilho fino com um "polegar" que acompanha a faixa
        val track = FrameLayout(this).apply { background = rounded(FN_BG, dp(2).toFloat()) }
        val thumb = View(this).apply { background = rounded(HINT_FG, dp(2).toFloat()) }
        track.addView(thumb, FrameLayout.LayoutParams(dp(40), dp(3)))
        col.addView(track, LinearLayout.LayoutParams(dp(120), dp(3)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, dp(2), 0, dp(6))
        })
        fun syncThumb() {
            val content = strip.width.toFloat()
            val view = scroll.width.toFloat()
            // escondida (ex.: grade fora da tela no híbrido) a largura é 0: nada a calcular
            if (content <= 0f || view <= 0f || track.width <= 0) return
            val trackW = track.width.toFloat()
            val tw = (trackW * (view / content)).coerceIn(minOf(dp(16).toFloat(), trackW), trackW)
            val lp = thumb.layoutParams
            if (lp.width != tw.toInt()) { lp.width = tw.toInt(); thumb.layoutParams = lp }
            val maxScroll = (content - view).coerceAtLeast(1f)
            thumb.translationX = (track.width - tw) * (scroll.scrollX / maxScroll)
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> syncThumb() }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncThumb() }

        // faixa de letras fica EM CIMA da grade (mais perto do texto e dos tokens)
        col.removeView(rows)
        col.addView(rows, col.indexOfChild(track) + 1)

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (mode == Mode.HIBRIDO) {
            // letra avulsa: volta ao QWERTY só para a próxima letra
            bottom.addView(kv("abc", FN_BG, 17f) {
                forceLetters = true
                hybridGrid = false
                showHybrid()
            }, keyParams(1.25f))
        } else {
            bottom.addView(kv("ABC", FN_BG, 17f) { setMode(Mode.QWERTY) }, keyParams(1.25f))
        }
        bottom.addView(kv(",", FN_BG, 22f) { punct(",") }, keyParams(0.9f))
        bottom.addView(spaceKey().also { gridSpaceKey = it }, keyParams(3.2f))
        bottom.addView(kv(".", FN_BG, 22f) { punct(".") }, keyParams(0.9f))
        bottom.addView(kv("?", FN_BG, 22f) { punct("?") }, keyParams(0.9f))
        col.addView(bottom)
        return col
    }

    private fun buildQwerty(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // fileira de números, como no Samsung (inclusive na tela de símbolos)
        val nums = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (d in "1234567890") nums.addView(charKey(d.toString(), 22f, null, NUMBER_OPTIONS[d].orEmpty()), keyParams(1f, NUM_H))
        col.addView(nums)

        when (layer) {
            Layer.LETTERS -> {
                val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
                for ((idx, chars) in rows.withIndex()) {
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    if (idx == 2) row.addView(shiftKey(), keyParams(1.45f))
                    for ((ci, ch) in chars.withIndex()) {
                        val base = ch.toString()
                        val k = charKey(base, 24f, HINTS[ch], accentOptions(ch))
                        letterKeys.add(k to base)
                        // fileira do meio recuada: o "a" e o "l" ganham meia tecla de área de toque na borda
                        var weight = 1f
                        if (idx == 1 && ci == 0) { weight = 1.5f; k.extraLeft = 1f / 3f }
                        if (idx == 1 && ci == chars.length - 1) { weight = 1.5f; k.extraRight = 1f / 3f }
                        row.addView(k, keyParams(weight))
                    }
                    if (idx == 2) row.addView(backspaceKey(), keyParams(1.45f))
                    col.addView(row)
                }
            }
            Layer.SYM1, Layer.SYM2 -> {
                val rows = if (layer == Layer.SYM1) SYM1_ROWS else SYM2_ROWS
                for ((idx, chars) in rows.withIndex()) {
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    if (idx == 2) row.addView(kv(if (layer == Layer.SYM1) "1/2" else "2/2", FN_BG, 17f) {
                        layer = if (layer == Layer.SYM1) Layer.SYM2 else Layer.SYM1; buildBody()
                    }, keyParams(1.45f))
                    for (ch in chars) row.addView(charKey(ch.toString(), 22f, null, emptyList()), keyParams(1f))
                    if (idx == 2) row.addView(backspaceKey(), keyParams(1.45f))
                    col.addView(row)
                }
            }
        }

        // última fileira no estilo Samsung: !#1  ⊞  ,  espaço  .  ↵
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bottom.addView(kv(if (layer == Layer.LETTERS) "!#1" else "ABC", FN_BG, 17f) {
            layer = if (layer == Layer.LETTERS) Layer.SYM1 else Layer.LETTERS; buildBody()
        }, keyParams(1.3f))
        // no lugar do globo do Samsung: alterna entre QWERTY e Híbrido
        bottom.addView(kv(bg = FN_BG, iconRes = if (mode == Mode.HIBRIDO) R.drawable.ic_keyboard else R.drawable.ic_rows) {
            setMode(if (mode == Mode.HIBRIDO) Mode.QWERTY else Mode.HIBRIDO)
        }.also { it.fg = ACCENT }, keyParams(1f))
        bottom.addView(kv(",", KEY_BG, 22f) { punct(",") }, keyParams(1f))
        bottom.addView(spaceKey(), keyParams(4f))
        bottom.addView(kv(".", KEY_BG, 22f) { punct(".") }, keyParams(1f))
        bottom.addView(enterKey(), keyParams(1.45f))
        col.addView(bottom)
        return col
    }

    private fun shiftKey(): KeyView =
        kv(bg = FN_BG, iconRes = R.drawable.ic_shift) {
            shift = when (shift) { Shift.OFF -> Shift.ONCE; Shift.ONCE -> Shift.LOCK; Shift.LOCK -> Shift.OFF }
            refreshShiftUi(); refresh()
        }.also { shiftView = it }

    /** Atualiza o ícone do ⇧ e os rótulos das letras, sem recriar as teclas. */
    private fun refreshShiftUi() {
        shiftView?.let { v ->
            v.icon = getDrawable(when (shift) {
                Shift.OFF -> R.drawable.ic_shift
                Shift.ONCE -> R.drawable.ic_shift_on
                Shift.LOCK -> R.drawable.ic_shift_lock
            })
            v.fg = if (shift == Shift.OFF) FG else ACCENT
            v.invalidate()
        }
        for ((k, base) in letterKeys) k.label = if (shift != Shift.OFF) base.uppercase() else base
    }

    private fun backspaceKey(): KeyView =
        kv(bg = FN_BG, iconRes = R.drawable.ic_backspace).also { repeating(it) { backspace() } }

    // ---------------------------------------------------------------- teclas e gestos

    private fun kv(
        label: String = "",
        bg: Int = KEY_BG,
        sp: Float = 22f,
        iconRes: Int = 0,
        hint: String? = null,
        bold: Boolean = false,
        onClick: ((View) -> Unit)? = null,
    ): KeyView = KeyView(this).apply {
        this.label = label
        this.bg = bg
        pressedBg = if (bg == 0) PRESSED_FLAT else PRESSED_BG
        fg = FG
        hintFg = HINT_FG
        textSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
        radiusPx = dp(10).toFloat()
        if (bg != 0) { borderColor = RIM; borderPx = 0.75f * resources.displayMetrics.density }
        insetX = dp(3).toFloat()
        insetY = dp(4).toFloat()
        this.bold = bold
        this.hint = hint
        if (iconRes != 0) {
            icon = getDrawable(iconRes)
            iconSizePx = dp(24)
        }
        if (onClick != null) setOnClickListener { tap(it); onClick(it) }
    }

    /**
     * Tecla de caractere: mostra a prévia ao tocar e digita ao soltar.
     * Segurando, abre o popup (símbolo + acentos); desliza para escolher e solta para digitar.
     */
    private fun charKey(base: String, sp: Float, hint: String?, options: List<String>): KeyView {
        fun shown() = if (shift != Shift.OFF) base.uppercase() else base
        val k = kv(shown(), KEY_BG, sp, hint = hint)
        val longPress = Runnable {
            hidePreview()
            if (haptic) k.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showAccents(k, options)
        }
        k.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    tap(v)
                    fingerX = ev.rawX; fingerY = ev.rawY
                    showPreview(k, shown())
                    if (options.isNotEmpty()) main.postDelayed(longPress, LONG_PRESS_MS)
                }
                MotionEvent.ACTION_MOVE -> if (accentPanel != null) moveAccent(ev.rawX, ev.rawY)
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    main.removeCallbacks(longPress)
                    hidePreview()
                    if (accentPanel != null) {
                        val choice = accentOptions.getOrNull(accentSel)
                        hideAccents()
                        if (choice != null) typeRaw(choice)
                    } else {
                        typeChar(base)
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    main.removeCallbacks(longPress)
                    hidePreview()
                    hideAccents()
                }
            }
            true
        }
        return k
    }

    /** Digita exatamente o texto (já com maiúscula aplicada, vindo do popup). */
    private fun typeRaw(s: String) {
        track(Telemetry.ACCENT, s.length)
        lastAutoSpace = false
        pieceStack.clear()
        commit(s)
    }

    /** Espaço: toque digita; arrastar para os lados move o cursor (como no Samsung). */
    private fun spaceKey(): KeyView {
        val k = kv(LANGUAGE_NAMES[language] ?: language, KEY_BG, 14f)
        spaceViews.add(k)
        var startX = 0f
        var dragging = false
        var switched = false
        var steps = 0
        // segurar ~1 s sem arrastar troca o idioma
        val hold = Runnable {
            switched = true
            if (haptic) k.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            switchLanguage()
        }
        k.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true; tap(v)
                    startX = ev.rawX; dragging = false; switched = false; steps = 0
                    if (languages.size > 1) main.postDelayed(hold, LANGUAGE_HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - startX
                    if (!dragging && !switched && abs(dx) > dp(14)) { dragging = true; main.removeCallbacks(hold) }
                    if (dragging) {
                        val target = (dx / dp(11)).toInt()
                        while (steps < target) { moveCursor(1); steps++ }
                        while (steps > target) { moveCursor(-1); steps-- }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    main.removeCallbacks(hold)
                    if (!dragging && !switched) space()
                }
                MotionEvent.ACTION_CANCEL -> { v.isPressed = false; main.removeCallbacks(hold) }
            }
            true
        }
        return k
    }

    private fun moveCursor(d: Int) {
        sendDownUpKeyEvents(if (d > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
        pieceStack.clear()
        lastAutoSpace = false
    }

    private fun accentOptions(ch: Char): List<String> {
        val hint = HINTS[ch]
        val acc = ACCENTS[ch].orEmpty().map { it.toString() }
        // no c, o ç vem primeiro (é o que se quer quase sempre em português)
        return if (ch == 'c') acc + listOfNotNull(hint) else listOfNotNull(hint) + acc
    }

    /** Segurar repete a ação (usado no apagar). */
    private fun repeating(v: View, action: () -> Unit) {
        val r = object : Runnable {
            override fun run() { action(); main.postDelayed(this, 55) }
        }
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { tap(view); view.isPressed = true; action(); main.postDelayed(r, 420) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { view.isPressed = false; main.removeCallbacks(r) }
            }
            true
        }
    }

    private fun tap(v: View) {
        if (haptic) v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun rounded(color: Int, radius: Float = dp(9).toFloat()) =
        GradientDrawable().apply { cornerRadius = radius; setColor(color) }

    /** Fundo arredondado com o contorno de luz das teclas (cônico: luz fina em cima, reflexo embaixo). */
    private fun lit(color: Int, radius: Float) = RimDrawable(color, RIM, key = 0.8f, bounce = 0.45f,
        strokePx = 0.75f * resources.displayMetrics.density, topRadius = radius, bottomRadius = radius, fade = 0f)

    /** [lit] que clareia ao apertar, como as teclas. */
    private fun litPressable(color: Int, radius: Float = dp(12).toFloat()) = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), lit(PRESSED_BG, radius))
        addState(intArrayOf(), lit(color, radius))
    }

    private fun pressable(color: Int, radius: Float = dp(12).toFloat()) = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), rounded(PRESSED_BG, radius))
        addState(intArrayOf(), rounded(color, radius))
    }

    /**
     * Altura das células da grade. No híbrido, a grade inteira fica com a MESMA altura
     * do QWERTY (números + 3 fileiras + inferior), para o teclado não pular na troca.
     */
    private fun gridCellH(): Int =
        if (mode == Mode.HIBRIDO) (NUM_H + 3 * KEY_H - (52 + 11)) / 3 else 68

    private fun keyParams(w: Float, heightDp: Int = KEY_H) =
        LinearLayout.LayoutParams(0, kh(heightDp), w).margins()

    /** Altura de tecla em px, já multiplicada pela altura escolhida nas configurações. */
    private fun kh(v: Int) = (v * heightScale * resources.displayMetrics.density).toInt()

    /** Teclas não têm margem: o espaçamento é desenhado dentro delas (ver KeyView.insetX/insetY). */
    private fun LinearLayout.LayoutParams.margins(): LinearLayout.LayoutParams = this

    private fun LinearLayout.LayoutParams.cardMargins(): LinearLayout.LayoutParams = apply {
        setMargins(dp(3), dp(4), dp(3), dp(4))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Traço fino (0,75 dp, ao menos 1 px) para os contornos. */
    private fun hairline() = maxOf(1, (0.75f * resources.displayMetrics.density).toInt())

    companion object {
        const val PREFS = Prefs.FILE
        const val KEY_MODE = Prefs.MODE
        const val KEY_RESET = Prefs.RESET
        const val KEY_LEARN = Prefs.LEARN
        const val HISTORY = "historico.tsv"
        private const val USER_WEIGHT = 3f
        private val DOC_WORD = Regex("\\p{L}+")
        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

        private const val BAR_H = 48
        private const val PHRASE_H = 36
        private const val PHRASE_DONE_SHOWN = 3
        private const val PHRASE_BAR = 1.5f
        private const val PHRASE_MIN_NEW = 3
        private val PHRASE_WORD = Regex("[\\p{L}\\p{N}']+")
        private const val PHRASE_DIR = "frases"
        private const val PHRASE_DELAY_MS = 120L
        /** Peso do seu histórico ao reordenar as frases (1 posição do modelo ≈ 1/PESO de encaixe). */
        private const val PHRASE_PERSONAL = 0.8f
        private val PHRASE_MARKER = Regex("<(\\w+)>(\\p{Punct}*)")
        private const val KEY_H = 60
        private const val NUM_H = 54
        private const val LONG_PRESS_MS = 350L
        private const val CHIP_MS = 60_000L
        private const val LANGUAGE_HOLD_MS = 900L
        /** Modo híbrido: quantas letras no QWERTY antes de a grade aparecer. */

        /** Idiomas disponíveis: lista de frequência de cada um e o nome mostrado no espaço. */
        val LANGUAGE_FILES = linkedMapOf("pt" to "words_pt.tsv", "en" to "words_en.tsv", "es" to "words_es.tsv")
        val LANGUAGE_NAMES = mapOf("pt" to "Português (BR)", "en" to "English (US)", "es" to "Español")

        /** Letras da faixa rolável da grade (a ordem na tela vem da previsão). */
        private const val ALL_LETTERS = "abcdefghijklmnopqrstuvwxyzçáâãàéêíóôõú"

        /** Ordem de preenchimento: o mais provável no centro, depois as bordas, depois os cantos. */
        private val GRID_ORDER = intArrayOf(4, 1, 7, 3, 5, 0, 2, 6, 8)

        /** Símbolo do canto de cada letra, igual ao Samsung. */
        private val HINTS: Map<Char, String> = run {
            val m = HashMap<Char, String>()
            "qwertyuiop".zip("+×÷=/_<>[]").forEach { (k, v) -> m[k] = v.toString() }
            "asdfghjkl".zip("!@#$%&*()").forEach { (k, v) -> m[k] = v.toString() }
            "zxcvbnm".zip("-'\":;,?").forEach { (k, v) -> m[k] = v.toString() }
            m
        }

        /** Acentos do popup de cada letra. */
        private val ACCENTS = mapOf(
            'a' to "áàâãäå", 'e' to "éêèë", 'i' to "íîìï", 'o' to "óôõòöø", 'u' to "úüùû",
            'c' to "çćč", 'n' to "ñń", 's' to "ßśš", 'y' to "ýÿ", 'z' to "žźż", 'g' to "ğ", 'l' to "ł",
        )

        /** Segurar um número: frações, sobrescrito e subscrito. */
        private val NUMBER_OPTIONS: Map<Char, List<String>> = mapOf(
            '1' to "½ ⅓ ¼ ⅕ ⅙ ⅛ ¹ ₁",
            '2' to "⅔ ⅖ ² ₂",
            '3' to "¾ ⅗ ⅜ ³ ₃",
            '4' to "⅘ ⁴ ₄",
            '5' to "⅚ ⅝ ⁵ ₅",
            '6' to "⁶ ₆",
            '7' to "⅞ ⁷ ₇",
            '8' to "⁸ ₈ ∞",
            '9' to "⁹ ₉",
            '0' to "⁰ ₀ ° ∅",
        ).mapValues { it.value.split(' ') }

        private val SYM1_ROWS = listOf("+×÷=/_<>[]", "!@#$%^&*()", "-'\":;,?")
        private val SYM2_ROWS = listOf("`~\\|{}€£¥¢", "°•§¶©®™✓…·", "«»¡¿¬‰¤")

        // paleta: vem do tema escolhido (KeyboardTheme); applyTheme troca tudo de uma vez
        private var BG = 0
        private var BAR_BG = 0
        private var KEY_BG = 0
        private var FN_BG = 0
        private var PRESSED_BG = 0
        private var PRESSED_FLAT = 0
        private var CELL_BG = 0
        private var CELL_PRESSED = 0
        private var PREVIEW_BG = 0
        private var MENU_BG = 0
        private var CHIP_BG = 0
        private var ACCENT_BG = 0
        private var ACCENT_PRESSED = 0
        private var ARMED_BG = 0
        private var ACCENT = 0
        private var FG = 0
        private var HINT_FG = 0
        private var DIVIDER = 0
        private var RIM = 0
        private var LIGHT_THEME = false

        private fun applyTheme(t: KeyboardTheme) {
            BG = t.bg; BAR_BG = t.bg; KEY_BG = t.key; FN_BG = t.fn
            PRESSED_BG = t.pressed; PRESSED_FLAT = t.pressedFlat
            CELL_BG = t.cell; CELL_PRESSED = t.cellPressed
            PREVIEW_BG = t.preview; MENU_BG = t.menu; CHIP_BG = t.chip
            ACCENT_BG = t.primary; ACCENT_PRESSED = t.primaryPressed; ARMED_BG = t.armed
            ACCENT = t.accent; FG = t.fg; HINT_FG = t.hintFg; DIVIDER = t.divider; RIM = t.rim
            LIGHT_THEME = t.light
        }

        init { applyTheme(KeyboardTheme.AMOLED) }

        /** Regiões do Traço: o QWERTY encolhido numa grade 3x3 (linha a linha). */
        private val REGIONS = listOf("qwe", "rtyu", "iop", "asd", "fgh", "jkl", "zxc", "vbnm", "")
        private val REGION_LABELS = listOf("qwe", "rtyu", "iop", "asd", "fgh", "jkl", "zxc", "vbnm", "")
        /** Célula fixa do espaço no Traço (embaixo à direita, como no QWERTY). */
        private const val SPACE_CELL = 8

        /** Letras do Traço em 2 fileiras: fileiras de cima e do meio no lugar; a 3ª à direita. */
        private val TRACE_ROWS = listOf("qwertyuiopzxc", "asdfghjklvbnm")
        /** Onde começam as letras da 3ª fileira do QWERTY em cada linha (respiro visual). */
        private val TRACE_SPLIT = intArrayOf(10, 9)
        /** Gesto calmo: tempo que enche a barrinha de uma célula, e bônus de onde o dedo soltou. */
        private const val CALM_FULL_MS = 500L
        private const val CALM_END_BONUS_MS = 250L

        /** Curva: o dedo muda de direção mais que ~50° dentro da célula. */
        private const val TURN_COS = 0.64f
        /** Segurar parado este tempo no toque armado só abre a grade, sem escrever. */
        private const val ARMED_HOLD_MS = 450L
        /** Sinais que grudam na palavra anterior (sem espaço antes). */
        private val GLUED_PUNCT = setOf(",", ".", "!", "?", ";", ":", "…")
    }
}
