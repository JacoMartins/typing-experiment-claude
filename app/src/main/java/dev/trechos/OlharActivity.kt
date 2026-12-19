package dev.trechos

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * EXPERIMENTO: dá para escolher entre 3 alvos grandes (esquerda, centro, direita) só com o olhar?
 *
 * A câmera frontal acha o rosto (MediaPipe, no aparelho) e mede para onde as íris e a cabeça
 * apontam. Você calibra olhando cada alvo e depois faz um teste de 15 rodadas que diz quantas
 * vezes ele acertou. Só funciona com esta tela aberta; as imagens são analisadas na memória e
 * descartadas: nada é salvo nem enviado.
 */
class OlharActivity : ComponentActivity() {

    private enum class Phase { IDLE, CALIBRATING, TESTING }

    private lateinit var zones: List<TextView>
    private lateinit var status: TextView
    private lateinit var result: TextView
    private lateinit var previewView: PreviewView
    private lateinit var calibrateBtn: Button
    private lateinit var testBtn: Button

    private var camExec: ExecutorService? = null
    private var landmarker: FaceLandmarker? = null
    private var lastTs = 0L

    // medidas suavizadas: [íris, olhar (blendshapes), cabeça]
    private var feat: FloatArray? = null
    private var blinkSince = 0L
    private var longBlinks = 0

    // calibração: média de cada alvo e o desvio típico de cada medida
    private var centers: Array<FloatArray>? = null
    private var spread = floatArrayOf(1f, 1f, 1f)

    private var phase = Phase.IDLE
    private var phaseStep = 0
    private var stepStart = 0L
    private var target = -1
    private val samples = Array(3) { ArrayList<FloatArray>() }
    private val votes = IntArray(3)
    private val trials = ArrayList<Pair<Int, Int>>()   // (alvo, resposta)

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else status.text = "Sem permissão da câmera, o teste não funciona."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        camExec?.shutdown()
        try { landmarker?.close() } catch (_: Exception) {}
        landmarker = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ tela

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }
        fun text(s: String, size: Float, color: Int = FG, bold: Boolean = false) = TextView(this).apply {
            text = s
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        col.addView(text("Teste do olhar", 22f, bold = true))
        col.addView(text("Experimento: escolher entre 3 alvos grandes só olhando. Segure o celular como " +
            "para digitar, com o rosto bem iluminado. A câmera só funciona com esta tela aberta; as imagens " +
            "são analisadas na memória e descartadas — nada é salvo nem enviado.", 14f, HINT).apply {
            setPadding(0, dp(6), 0, dp(12))
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        zones = listOf("Esquerda", "Centro", "Direita").map { name ->
            text(name, 16f, bold = true).apply {
                gravity = Gravity.CENTER
                background = zoneBg(false, false)
            }
        }
        for (z in zones) row.addView(z, LinearLayout.LayoutParams(0, dp(200), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        col.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        status = text("Abrindo a câmera…", 14f).apply { setPadding(0, dp(12), 0, dp(4)) }
        col.addView(status)
        result = text("", 15f, bold = true).apply { setPadding(0, dp(4), 0, dp(12)) }
        col.addView(result)

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        calibrateBtn = Button(this).apply { text = "Calibrar"; setOnClickListener { startCalibration() } }
        testBtn = Button(this).apply { text = "Testar (15)"; isEnabled = false; setOnClickListener { startTest() } }
        buttons.addView(calibrateBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(testBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(buttons)

        previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        col.addView(previewView, LinearLayout.LayoutParams(dp(120), dp(160)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12)
        })
        col.addView(text("Piscada longa (≥ 0,4 s) conta como \"confirmar\": o contador aparece acima.", 12f, HINT).apply {
            setPadding(0, dp(8), 0, 0); gravity = Gravity.CENTER
        })
        return ScrollView(this).apply {
            setBackgroundColor(BG)
            addView(col)
        }
    }

    private fun zoneBg(lit: Boolean, isTarget: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat()
        setColor(if (lit) LIT else ZONE)
        setStroke(if (isTarget) dp(4) else dp(1), if (isTarget) ACCENT else EDGE)
    }

    private fun paintZones(lit: Int) {
        for ((i, z) in zones.withIndex()) z.background = zoneBg(i == lit, i == target)
    }

    // ------------------------------------------------------------------ câmera + rosto

    private fun startCamera() {
        try {
            val opts = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumFaces(1)
                .setOutputFaceBlendshapes(true)
                .setResultListener { r: FaceLandmarkerResult, _ -> runOnUiThread { onFace(r) } }
                .setErrorListener { e -> runOnUiThread { status.text = "Erro no detector: ${e.message}" } }
                .build()
            landmarker = FaceLandmarker.createFromOptions(this, opts)
        } catch (t: Throwable) {
            CrashLog.record(this, t)
            status.text = "O detector de rosto não abriu: ${t.message}"
            return
        }
        val exec = Executors.newSingleThreadExecutor()
        camExec = exec
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build()
                preview.setSurfaceProvider(previewView.surfaceProvider)
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(exec) { proxy -> analyze(proxy) }
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
                status.text = "Procurando o rosto…"
            } catch (t: Throwable) {
                CrashLog.record(this, t)
                status.text = "A câmera não abriu: ${t.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(proxy: ImageProxy) {
        val lm = landmarker
        if (lm == null) { proxy.close(); return }
        val bmp: Bitmap
        val rot: Int
        try {
            bmp = proxy.toBitmap()
            rot = proxy.imageInfo.rotationDegrees
        } finally {
            proxy.close()
        }
        val up = if (rot == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height,
            Matrix().apply { postRotate(rot.toFloat()) }, true)
        var ts = SystemClock.uptimeMillis()
        if (ts <= lastTs) ts = lastTs + 1
        lastTs = ts
        try { lm.detectAsync(BitmapImageBuilder(up).build(), ts) } catch (_: Exception) {}
    }

    private fun onFace(r: FaceLandmarkerResult) {
        val faces = r.faceLandmarks()
        if (faces.isEmpty() || faces[0].size < 478) {
            status.text = "Rosto não encontrado (ilumine o rosto e segure o celular de frente)."
            paintZones(-1)
            return
        }
        val p = faces[0]
        val shapes = r.faceBlendshapes().orElse(null)?.firstOrNull()?.associate { it.categoryName() to it.score() } ?: emptyMap()
        fun s(n: String) = shapes[n] ?: 0f
        val now = SystemClock.uptimeMillis()

        // piscada: com os olhos fechados as medidas não valem
        val blink = (s("eyeBlinkLeft") + s("eyeBlinkRight")) / 2f
        if (blink > 0.5f) {
            if (blinkSince == 0L) blinkSince = now
            status.text = "Olhos fechados…"
            return
        }
        if (blinkSince != 0L && now - blinkSince >= 400) longBlinks++
        blinkSince = 0L

        // íris dentro do olho (0 = canto esquerdo da imagem, 1 = direito), média dos dois olhos
        fun ratio(iris: Int, a: Int, b: Int): Float {
            val w = p[b].x() - p[a].x()
            return if (kotlin.math.abs(w) < 1e-4f) 0.5f else (p[iris].x() - p[a].x()) / w
        }
        val iris = (ratio(468, 33, 133) + ratio(473, 362, 263)) / 2f
        val look = (s("eyeLookOutRight") + s("eyeLookInLeft")) - (s("eyeLookOutLeft") + s("eyeLookInRight"))
        val cheekW = p[454].x() - p[234].x()
        val head = if (kotlin.math.abs(cheekW) < 1e-4f) 0.5f else (p[1].x() - p[234].x()) / cheekW
        val raw = floatArrayOf(iris, look, head)
        val f = feat?.let { old -> FloatArray(3) { old[it] + SMOOTH * (raw[it] - old[it]) } } ?: raw
        feat = f

        val guess = classify(f)
        status.text = String.format(java.util.Locale.US,
            "íris %.3f   olhar %+.2f   cabeça %.3f   piscadas longas: %d", f[0], f[1], f[2], longBlinks)
        step(now, f, guess)
        paintZones(guess)
    }

    // ------------------------------------------------------------------ calibração e teste

    private fun classify(f: FloatArray): Int {
        val c = centers ?: return -1
        var best = -1
        var bestD = Float.MAX_VALUE
        for (z in 0 until 3) {
            var d = 0f
            for (k in 0 until 3) { val v = (f[k] - c[z][k]) / spread[k]; d += v * v }
            if (d < bestD) { bestD = d; best = z }
        }
        return best
    }

    private fun startCalibration() {
        if (feat == null) { result.text = "Espere o rosto aparecer antes de calibrar."; return }
        for (s in samples) s.clear()
        phase = Phase.CALIBRATING
        phaseStep = 0
        stepStart = SystemClock.uptimeMillis()
        target = CAL_ORDER[0]
        calibrateBtn.isEnabled = false; testBtn.isEnabled = false
        result.text = "Calibrando: olhe para o alvo destacado (sem mexer muito a cabeça)."
    }

    private fun startTest() {
        trials.clear()
        phase = Phase.TESTING
        phaseStep = 0
        stepStart = SystemClock.uptimeMillis()
        target = (0 until 3).random()
        votes.fill(0)
        calibrateBtn.isEnabled = false; testBtn.isEnabled = false
        result.text = "Teste: olhe para o alvo destacado."
    }

    private fun step(now: Long, f: FloatArray, guess: Int) {
        val t = now - stepStart
        when (phase) {
            Phase.IDLE -> {}
            Phase.CALIBRATING -> {
                if (t > SETTLE_MS) samples[target].add(f.copyOf())
                if (t < CAL_STEP_MS) return
                phaseStep++
                if (phaseStep < CAL_ORDER.size) { target = CAL_ORDER[phaseStep]; stepStart = now; return }
                finishCalibration()
            }
            Phase.TESTING -> {
                if (t > TEST_STEP_MS - VOTE_MS && guess >= 0) votes[guess]++
                if (t < TEST_STEP_MS) return
                val answer = votes.indices.maxByOrNull { votes[it] }?.takeIf { votes[it] > 0 } ?: -1
                trials.add(target to answer)
                votes.fill(0)
                if (trials.size >= TEST_TRIALS) { finishTest(); return }
                target = (0 until 3).filter { it != target }.random()
                stepStart = now
                result.text = "Teste: ${trials.size}/$TEST_TRIALS"
            }
        }
    }

    private fun finishCalibration() {
        phase = Phase.IDLE
        target = -1
        calibrateBtn.isEnabled = true
        if (samples.any { it.size < 5 }) {
            result.text = "Poucas medidas (rosto sumiu?). Calibre de novo."
            return
        }
        val c = Array(3) { z -> FloatArray(3) { k -> samples[z].map { it[k] }.average().toFloat() } }
        val sd = FloatArray(3) { k ->
            val v = (0 until 3).map { z -> samples[z].map { (it[k] - c[z][k]).let { d -> d * d } }.average() }.average()
            sqrt(v).toFloat().coerceAtLeast(1e-3f)
        }
        centers = c
        spread = sd
        // separação: menor distância entre alvos, em desvios típicos
        var minSep = Float.MAX_VALUE
        for (a in 0 until 3) for (b in a + 1 until 3) {
            var d = 0f
            for (k in 0 until 3) { val v = (c[a][k] - c[b][k]) / sd[k]; d += v * v }
            minSep = minOf(minSep, sqrt(d))
        }
        val nota = when { minSep >= 4f -> "boa"; minSep >= 2f -> "razoável"; else -> "fraca" }
        result.text = String.format(java.util.Locale.US,
            "Calibrado. Separação entre os alvos: %.1f (%s). Agora toque em Testar.", minSep, nota)
        testBtn.isEnabled = true
    }

    private fun finishTest() {
        phase = Phase.IDLE
        target = -1
        calibrateBtn.isEnabled = true; testBtn.isEnabled = true
        val ok = trials.count { it.first == it.second }
        val per = (0 until 3).joinToString("   ") { z ->
            val n = trials.count { it.first == z }
            "${listOf("E", "C", "D")[z]} ${trials.count { it.first == z && it.second == z }}/$n"
        }
        result.text = "Acertos: $ok/${trials.size} (${100 * ok / trials.size}%)   —   $per"
    }

    companion object {
        private const val MODEL = "face_landmarker.task"
        private const val SMOOTH = 0.35f
        private val CAL_ORDER = intArrayOf(1, 0, 2, 1, 2, 0)
        private const val CAL_STEP_MS = 2200L
        private const val SETTLE_MS = 700L
        private const val TEST_TRIALS = 15
        private const val TEST_STEP_MS = 1800L
        private const val VOTE_MS = 600L

        private val BG = Color.parseColor("#0E0F11")
        private val FG = Color.parseColor("#ECECEC")
        private val HINT = Color.parseColor("#9A9AA0")
        private val ZONE = Color.parseColor("#1E2024")
        private val LIT = Color.parseColor("#2F4A7A")
        private val EDGE = Color.parseColor("#3A3C42")
        private val ACCENT = Color.parseColor("#8AB4F8")
    }
}
