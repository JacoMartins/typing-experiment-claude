package dev.trechos.gaze

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.camera.core.ImageProxy
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * O que a tela de teste do olhar e o teclado compartilham: o detector de rosto (MediaPipe, no
 * aparelho), as medidas tiradas de cada quadro e a calibração (3 alvos: esquerda, centro, direita).
 */
object GazeCore {
    const val MODEL = "face_landmarker.task"
    const val SMOOTH = 0.35f
    /** Olhos fechados acima disto (0 a 1). */
    const val BLINK = 0.5f

    /** Medidas de um quadro: [íris, olhar (blendshapes), cabeça] e o quanto os olhos estão fechados. */
    class Sample(val feat: FloatArray, val blink: Float)

    fun createLandmarker(ctx: Context, onResult: (FaceLandmarkerResult) -> Unit, onError: (String) -> Unit): FaceLandmarker {
        val opts = FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumFaces(1)
            .setOutputFaceBlendshapes(true)
            .setResultListener { r: FaceLandmarkerResult, _ -> onResult(r) }
            .setErrorListener { e -> onError(e.message ?: e.javaClass.simpleName) }
            .build()
        return FaceLandmarker.createFromOptions(ctx, opts)
    }

    /** Quadro da câmera já de pé (girado como a tela). Fecha o [proxy]. */
    fun uprightBitmap(proxy: ImageProxy): Bitmap {
        val bmp: Bitmap
        val rot: Int
        try {
            bmp = proxy.toBitmap()
            rot = proxy.imageInfo.rotationDegrees
        } finally {
            proxy.close()
        }
        return if (rot == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height,
            Matrix().apply { postRotate(rot.toFloat()) }, true)
    }

    /** As medidas do rosto deste resultado, ou null se não há rosto. */
    fun sample(r: FaceLandmarkerResult): Sample? {
        val faces = r.faceLandmarks()
        if (faces.isEmpty() || faces[0].size < 478) return null
        val p = faces[0]
        val shapes = r.faceBlendshapes().orElse(null)?.firstOrNull()?.associate { it.categoryName() to it.score() } ?: emptyMap()
        fun s(n: String) = shapes[n] ?: 0f
        // íris dentro do olho (0 = canto esquerdo da imagem, 1 = direito), média dos dois olhos
        fun ratio(iris: Int, a: Int, b: Int): Float {
            val w = p[b].x() - p[a].x()
            return if (abs(w) < 1e-4f) 0.5f else (p[iris].x() - p[a].x()) / w
        }
        val iris = (ratio(468, 33, 133) + ratio(473, 362, 263)) / 2f
        val look = (s("eyeLookOutRight") + s("eyeLookInLeft")) - (s("eyeLookOutLeft") + s("eyeLookInRight"))
        val cheekW = p[454].x() - p[234].x()
        val head = if (abs(cheekW) < 1e-4f) 0.5f else (p[1].x() - p[234].x()) / cheekW
        return Sample(floatArrayOf(iris, look, head), (s("eyeBlinkLeft") + s("eyeBlinkRight")) / 2f)
    }

    /** Média de cada alvo e o desvio típico de cada medida; classifica pelo alvo mais perto. */
    class Calibration(val centers: Array<FloatArray>, val spread: FloatArray) {
        fun classify(f: FloatArray): Int {
            var best = -1
            var bestD = Float.MAX_VALUE
            for (z in centers.indices) {
                var d = 0f
                for (k in f.indices) { val v = (f[k] - centers[z][k]) / spread[k]; d += v * v }
                if (d < bestD) { bestD = d; best = z }
            }
            return best
        }

        /** Menor distância entre dois alvos, em desvios típicos (≥ 4 boa, ≥ 2 razoável). */
        fun separation(): Float {
            var min = Float.MAX_VALUE
            for (a in centers.indices) for (b in a + 1 until centers.size) {
                var d = 0f
                for (k in spread.indices) { val v = (centers[a][k] - centers[b][k]) / spread[k]; d += v * v }
                min = minOf(min, sqrt(d))
            }
            return min
        }

        fun encode(): String = (centers.map { it.joinToString(",") } + spread.joinToString(",")).joinToString(";")

        companion object {
            fun fromSamples(samples: List<List<FloatArray>>): Calibration {
                val c = Array(samples.size) { z -> FloatArray(3) { k -> samples[z].map { it[k] }.average().toFloat() } }
                val sd = FloatArray(3) { k ->
                    val v = samples.indices.map { z -> samples[z].map { (it[k] - c[z][k]).let { d -> d * d } }.average() }.average()
                    sqrt(v).toFloat().coerceAtLeast(1e-3f)
                }
                return Calibration(c, sd)
            }

            fun decode(s: String?): Calibration? = try {
                val parts = s!!.split(';').map { p -> p.split(',').map { it.toFloat() }.toFloatArray() }
                if (parts.size != 4 || parts.any { it.size != 3 }) null
                else Calibration(Array(3) { parts[it] }, parts[3])
            } catch (_: Exception) { null }
        }
    }

    const val PREF_CAL = "olhar_calibracao"
    const val PREF_ON = "olhar_frases"

    fun loadCalibration(prefs: SharedPreferences) = Calibration.decode(prefs.getString(PREF_CAL, null))
    fun saveCalibration(prefs: SharedPreferences, c: Calibration) = prefs.edit().putString(PREF_CAL, c.encode()).apply()
}
