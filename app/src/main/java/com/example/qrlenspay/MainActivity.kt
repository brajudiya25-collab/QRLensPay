package com.example.qrlenspay

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import androidx.camera.view.PreviewView
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lens entry describes one physical/logical back camera available on the device,
 * classified by its 35mm-equivalent focal length so we can label it
 * Ultra-wide / Wide / Telephoto and let the user cycle through them.
 */
data class LensOption(
    val cameraId: String,
    val selector: CameraSelector,
    val focalLengthMm: Float,
    val label: String
)

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var btnSwitchLens: MaterialButton
    private lateinit var statusText: android.widget.TextView

    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null

    private val lensOptions = mutableListOf<LensOption>()
    private var currentLensIndex = 0

    // Prevents spamming the payment-app chooser on every frame once a code is found
    private var isHandlingScan = false

    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
    )

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(this, "Camera permission ke bina scan nahi ho sakta", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        btnSwitchLens = findViewById(R.id.btnSwitchLens)
        statusText = findViewById(R.id.statusText)

        cameraExecutor = Executors.newSingleThreadExecutor()

        btnSwitchLens.setOnClickListener { switchToNextLens() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ---------- Camera + lens discovery ----------

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            cameraProvider = providerFuture.get()
            discoverBackLenses()
            bindUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    /** Enumerates every back-facing camera CameraX can see and classifies it by focal length. */
    private fun discoverBackLenses() {
        lensOptions.clear()
        val provider = cameraProvider ?: return

        for (cameraInfo in provider.availableCameraInfos) {
            val selector = cameraInfo.cameraSelector
            if (!CameraSelector.DEFAULT_BACK_CAMERA.filter(listOf(cameraInfo)).contains(cameraInfo)) {
                continue // skip front-facing cameras
            }
            val camera2Info = Camera2CameraInfo.from(cameraInfo)
            val cameraId = camera2Info.cameraId
            val focalLengths = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
            )
            val focal = focalLengths?.firstOrNull() ?: continue

            // Only keep sensors inside a resolution band that covers ultra-wide (~8MP)
            // and macro (~2-5MP) lenses, while excluding the high-resolution main wide
            // sensor (e.g. 64MP/108MP) and any pure depth sensor. This is tuned per the
            // user's request to use Ultra-wide + Macro only, since the main wide lens
            // was focusing poorly for close-range QR scanning on their device.
            val pixelArray = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE
            )
            val megapixels = pixelArray?.let { (it.width.toLong() * it.height.toLong()) / 1_000_000.0 } ?: 0.0
            if (megapixels < MIN_USABLE_MEGAPIXELS || megapixels > MAX_USABLE_MEGAPIXELS) {
                Log.d(TAG, "Skipping camera $cameraId (${"%.1f".format(megapixels)}MP) — outside Ultra-wide/Macro band")
                continue
            }

            lensOptions.add(
                LensOption(
                    cameraId = cameraId,
                    selector = CameraSelector.Builder()
                        .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == cameraId } }
                        .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                        .build(),
                    focalLengthMm = focal,
                    label = ""
                )
            )
        }

        if (lensOptions.isEmpty()) {
            // Fallback: just use the plain default back camera (only hit if neither
            // ultra-wide nor macro survived the resolution-band filter above).
            lensOptions.add(
                LensOption(
                    cameraId = "default",
                    selector = CameraSelector.DEFAULT_BACK_CAMERA,
                    focalLengthMm = 0f,
                    label = "Default"
                )
            )
            return
        }

        // Sort ascending by focal length: smallest focal length = widest field of view = ultra-wide,
        // the other short-focal-length sensor in this band is the macro lens.
        lensOptions.sortBy { it.focalLengthMm }

        val labeled = lensOptions.mapIndexed { index, lens ->
            val label = when {
                lensOptions.size == 1 -> "Ultra-wide"
                index == 0 -> "Ultra-wide"
                index == 1 -> "Macro"
                else -> "Lens ${index + 1}"
            }
            lens.copy(label = label)
        }
        lensOptions.clear()
        lensOptions.addAll(labeled)

        // Start on Ultra-wide (better field of view / focus distance for QR scanning).
        currentLensIndex = 0
    }

    private fun switchToNextLens() {
        if (lensOptions.size <= 1) {
            Toast.makeText(this, "Is device par sirf ek hi back lens available hai", Toast.LENGTH_SHORT).show()
            return
        }
        currentLensIndex = (currentLensIndex + 1) % lensOptions.size
        bindUseCases()
    }

    // ---------- Use case binding: preview + QR analysis ----------

    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        if (lensOptions.isEmpty()) return

        provider.unbindAll()

        val lens = lensOptions[currentLensIndex]
        btnSwitchLens.text = "Lens: ${lens.label}  ·  tap to switch"

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }

        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(cameraExecutor) { imageProxy -> analyzeFrame(imageProxy) }

        try {
            provider.bindToLifecycle(this, lens.selector, preview, analysis)
        } catch (e: Exception) {
            Log.e(TAG, "Lens bind failed, falling back to default back camera", e)
            try {
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e2: Exception) {
                Toast.makeText(this, "Camera start nahi ho payi: ${e2.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    @androidx.camera.core.ExperimentalGetImage
    private fun analyzeFrame(imageProxy: ImageProxy) {
        if (isHandlingScan) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }
        val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)

        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                val value = barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
                if (value != null && !isHandlingScan) {
                    isHandlingScan = true
                    runOnUiThread { handleScannedValue(value) }
                }
            }
            .addOnFailureListener { e -> Log.e(TAG, "Barcode scan failed", e) }
            .addOnCompleteListener { imageProxy.close() }
    }

    // ---------- What to do once a QR payload is found ----------

    private fun handleScannedValue(raw: String) {
        statusText.text = "QR mil gaya — payment app khol rahe hain..."

        val uri = Uri.parse(raw)
        val isUpi = raw.startsWith("upi://", ignoreCase = true) || uri.scheme.equals("upi", ignoreCase = true)

        if (isUpi) {
            openPaymentChooser(raw)
        } else if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
            // Non-UPI QR: open as link instead (nothing to pay here)
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "Link kholne wala app nahi mila", Toast.LENGTH_SHORT).show()
            }
            resumeScanningAfterDelay()
        } else {
            Toast.makeText(this, "Ye payment QR nahi lagta: $raw", Toast.LENGTH_LONG).show()
            resumeScanningAfterDelay()
        }
    }

    /** Launches Android's app chooser so the user can pick ANY installed UPI app (GPay/PhonePe/Paytm/BHIM/etc). */
    private fun openPaymentChooser(upiUri: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(upiUri))
            val chooser = Intent.createChooser(intent, "Payment app chuno")
            startActivity(chooser)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Koi UPI payment app installed nahi mila", Toast.LENGTH_LONG).show()
        }
        // Give the user time to switch apps; resume scanning when they come back.
        resumeScanningAfterDelay()
    }

    private fun resumeScanningAfterDelay() {
        previewView.postDelayed({
            isHandlingScan = false
            statusText.text = "QR code ko frame ke andar laayein"
        }, 2500)
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        scanner.close()
    }

    companion object {
        private const val TAG = "QRLensPay"

        // Only sensors inside this resolution band are offered in the lens-switch list:
        // this keeps Ultra-wide (~8MP) and Macro (~2-5MP) while excluding the high-res
        // main wide sensor (64MP/108MP) and anything smaller than a real camera (e.g. 1MP).
        private const val MIN_USABLE_MEGAPIXELS = 1.5
        private const val MAX_USABLE_MEGAPIXELS = 20.0
    }
}
