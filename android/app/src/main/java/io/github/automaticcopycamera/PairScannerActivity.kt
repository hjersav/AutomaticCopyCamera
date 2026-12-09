package io.github.automaticcopycamera

import android.app.Activity
import android.content.Intent
import android.graphics.PointF
import android.os.Bundle
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.ZoomSuggestionOptions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlin.math.roundToInt

enum class PairScan(val prompt: String) {
    LOCAL("Scan Pair phone from the PC window"),
    TOR("Scan Pair over Tor from the PC window"),
    RECONNECT("Scan Reconnect QR from the PC window"),
    TOR_SETUP("Scan Tor setup QR from the PC window"),
    REMOTE_SETUP("Scan Remote setup QR from the PC window");

    fun accepts(text: String): Boolean {
        if (this == REMOTE_SETUP) return text.startsWith("ACCR1:")
        val code = runCatching { ReceiverCode.parse(text) }.getOrNull() ?: return false
        return when (this) {
            LOCAL -> code.pairing && code.onion == null
            TOR -> code.pairing && code.onion != null
            RECONNECT -> !code.pairing && code.onion == null
            TOR_SETUP -> !code.pairing && code.onion != null
            REMOTE_SETUP -> false
        }
    }
}

class PairScannerActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var prompt: TextView
    private lateinit var switch: Button
    private lateinit var purpose: PairScan
    private var provider: ProcessCameraProvider? = null
    private var previewUseCase: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var camera: Camera? = null
    private var decoder: BarcodeScanner? = null
    private var front = false
    private var rejectedCode: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        purpose = runCatching { PairScan.valueOf(intent.getStringExtra(EXTRA_PURPOSE).orEmpty()) }
            .getOrElse {
                finish()
                return
            }
        front = savedInstanceState?.getBoolean("front") == true
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ViewCompat.setOnApplyWindowInsetsListener(layout) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        preview = PreviewView(this)
        prompt = TextView(this).apply {
            text = purpose.prompt
            gravity = Gravity.CENTER
            val padding = (12 * resources.displayMetrics.density).roundToInt()
            setPadding(padding, padding, padding, padding)
        }
        switch = Button(this).apply {
            visibility = View.GONE
            setOnClickListener {
                front = !front
                bindCamera()
            }
        }
        var tappedPosition: PointF? = null
        preview.setOnClickListener {
            val position = tappedPosition ?: PointF(preview.width / 2f, preview.height / 2f)
            val point = preview.meteringPointFactory.createPoint(position.x, position.y)
            camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
        }
        val focus = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true
            override fun onSingleTapUp(event: MotionEvent): Boolean {
                tappedPosition = PointF(event.x, event.y)
                return preview.performClick().also { tappedPosition = null }
            }
        })
        preview.setOnTouchListener { _, event -> focus.onTouchEvent(event) }
        layout.addView(prompt, LinearLayout.LayoutParams(-1, -2))
        layout.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
        layout.addView(switch, LinearLayout.LayoutParams(-1, -2))
        setContentView(layout)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isFinishing || isDestroyed) return@addListener
            try {
                val ready = future.get()
                val rear = ready.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                val selfie = ready.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                check(rear || selfie)
                front = selfie && (front || !rear)
                switch.visibility = if (rear && selfie) View.VISIBLE else View.GONE
                provider = ready
                bindCamera()
            } catch (_: Exception) {
                prompt.text = "Could not open the scanner camera."
            }
        }, mainExecutor)
    }

    private fun bindCamera() {
        val provider = provider ?: return
        releaseCamera()
        rejectedCode = null
        prompt.text = purpose.prompt
        switch.text = if (front) "Switch to rear camera" else "Switch to front camera"
        val previewCase = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        val analysisCase = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(
                    Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                )).build())
            .build()
        previewUseCase = previewCase
        analysis = analysisCase
        try {
            val lens = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            val selected = provider.bindToLifecycle(this, lens, previewCase, analysisCase)
            camera = selected
            val maxZoom = (selected.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f).coerceAtMost(4f)
            val options = BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            if (maxZoom > 1f) {
                options.setZoomSuggestionOptions(ZoomSuggestionOptions.Builder { ratio ->
                    if (!isScanning(analysisCase)) return@Builder false
                    selected.cameraControl.setZoomRatio(ratio.coerceIn(1f, maxZoom))
                    true
                }.setMaxSupportedZoomRatio(maxZoom).build())
            }
            val reader = BarcodeScanning.getClient(options.build())
            decoder = reader
            analysisCase.setAnalyzer(mainExecutor) { frame -> analyze(analysisCase, reader, frame) }
        } catch (_: Exception) {
            releaseCamera()
            prompt.text = "Could not open the scanner camera."
        }
    }

    private fun isScanning(useCase: ImageAnalysis) =
        analysis === useCase && !isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(useCase: ImageAnalysis, reader: BarcodeScanner, frame: ImageProxy) {
        if (!isScanning(useCase)) {
            frame.close()
            return
        }
        val image = frame.image
        if (image == null) {
            frame.close()
            return
        }
        val result = try {
            reader.process(InputImage.fromMediaImage(image, frame.imageInfo.rotationDegrees))
        } catch (_: RuntimeException) {
            frame.close()
            prompt.text = "QR scanner unavailable."
            return
        }
        result.addOnCompleteListener(mainExecutor) { completed ->
            frame.close()
            if (!isScanning(useCase)) return@addOnCompleteListener
            if (!completed.isSuccessful) {
                prompt.text = "QR scanner unavailable."
                return@addOnCompleteListener
            }
            for (code in completed.result) {
                val text = code.rawValue ?: continue
                if (text == rejectedCode) continue
                if (!purpose.accepts(text)) {
                    rejectedCode = text
                    prompt.text = "Wrong QR. ${purpose.prompt}."
                    continue
                }
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_CODE, text))
                finish()
                break
            }
        }
    }

    private fun releaseCamera() {
        val oldAnalysis = analysis
        analysis = null
        oldAnalysis?.clearAnalyzer()
        val useCases = listOfNotNull(previewUseCase, oldAnalysis)
        if (useCases.isNotEmpty()) provider?.unbind(*useCases.toTypedArray())
        previewUseCase = null
        camera = null
        decoder?.close()
        decoder = null
    }

    override fun onDestroy() {
        releaseCamera()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("front", front)
    }

    companion object {
        const val EXTRA_PURPOSE = "scan-purpose"
        const val EXTRA_CODE = "scan-code"
    }
}
