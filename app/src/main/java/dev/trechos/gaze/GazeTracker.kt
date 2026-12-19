package dev.trechos.gaze

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * O olhar dentro do teclado: câmera frontal + detector de rosto enquanto [start] está valendo.
 * Avisa (na thread principal) quando o olhar PARA num alvo ([onZone]: 0 esquerda, 1 centro,
 * 2 direita, -1 sem rosto) e quando há uma piscada longa ([onLongBlink]).
 * O serviço do teclado não tem ciclo de vida de tela: este objeto faz o papel para a CameraX.
 */
class GazeTracker(
    private val ctx: Context,
    private val cal: GazeCore.Calibration,
    private val onZone: (Int) -> Unit,
    private val onLongBlink: () -> Unit,
    private val onError: (String) -> Unit,
) : LifecycleOwner {

    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    private val main = Handler(Looper.getMainLooper())
    private var exec: ExecutorService? = null
    private var landmarker: FaceLandmarker? = null
    private var provider: ProcessCameraProvider? = null
    private var lastTs = 0L
    private var running = false

    private var feat: FloatArray? = null
    private var candidate = -2
    private var candidateSince = 0L
    private var zone = -2
    private var blinkSince = 0L

    fun start() {
        if (running) return
        running = true
        registry.currentState = Lifecycle.State.CREATED
        try {
            landmarker = GazeCore.createLandmarker(ctx,
                onResult = { r -> val s = GazeCore.sample(r); main.post { if (running) onSample(s) } },
                onError = { m -> main.post { if (running) onError(m) } })
        } catch (t: Throwable) {
            onError("o detector de rosto não abriu: ${t.message}")
            stop()
            return
        }
        val ex = Executors.newSingleThreadExecutor()
        exec = ex
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            if (!running) return@addListener
            try {
                val p = future.get()
                provider = p
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(ex) { proxy ->
                    val lm = landmarker
                    if (lm == null || !running) { proxy.close(); return@setAnalyzer }
                    val up = GazeCore.uprightBitmap(proxy)
                    var ts = SystemClock.uptimeMillis()
                    if (ts <= lastTs) ts = lastTs + 1
                    lastTs = ts
                    try { lm.detectAsync(BitmapImageBuilder(up).build(), ts) } catch (_: Exception) {}
                }
                p.unbindAll()
                p.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                registry.currentState = Lifecycle.State.RESUMED
            } catch (t: Throwable) {
                onError("a câmera não abriu no teclado: ${t.message}")
                stop()
            }
        }, ContextCompat.getMainExecutor(ctx))
    }

    fun stop() {
        if (!running && landmarker == null) return
        running = false
        try { provider?.unbindAll() } catch (_: Exception) {}
        provider = null
        if (registry.currentState != Lifecycle.State.INITIALIZED) registry.currentState = Lifecycle.State.DESTROYED
        exec?.shutdown()
        exec = null
        val lm = landmarker
        landmarker = null
        // o detector pode estar no meio de um quadro: fecha depois
        main.postDelayed({ try { lm?.close() } catch (_: Exception) {} }, 300)
    }

    private fun onSample(s: GazeCore.Sample?) {
        val now = SystemClock.uptimeMillis()
        if (s == null) { setZone(-1, now); return }
        if (s.blink > GazeCore.BLINK) {
            if (blinkSince == 0L) blinkSince = now
            return
        }
        if (blinkSince != 0L) {
            val dur = now - blinkSince
            blinkSince = 0L
            // longa, mas não "fechei os olhos para descansar"
            if (dur in LONG_BLINK_MS..MAX_BLINK_MS) onLongBlink()
        }
        val f = feat?.let { old -> FloatArray(3) { old[it] + GazeCore.SMOOTH * (s.feat[it] - old[it]) } } ?: s.feat
        feat = f
        setZone(cal.classify(f), now)
    }

    /** Só avisa quando o olhar fica no mesmo alvo por um tempinho (sem tremer entre dois). */
    private fun setZone(z: Int, now: Long) {
        if (z != candidate) { candidate = z; candidateSince = now; return }
        if (z != zone && now - candidateSince >= STABLE_MS) { zone = z; onZone(z) }
    }

    companion object {
        private const val STABLE_MS = 250L
        private const val LONG_BLINK_MS = 450L
        private const val MAX_BLINK_MS = 2000L
    }
}
