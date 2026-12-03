
package com.example.qrlenspay

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class LensOption(
    val cameraId: String,
    val selector: CameraSelector,
    val megapixels: Double,
    val label: String
)

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var spinnerLens: Spinner
    private lateinit var btnSwitchCamera: MaterialButton
    private lateinit var statusText: TextView

    private lateinit var cameraExecutor: ExecutorService

    private var cameraProvider: ProcessCameraProvider? = null

    private val backLenses = mutableListOf<LensOption>()

    private var frontSelector: CameraSelector? = null

    private var isFrontCamera = false
    private var isUpdatingSpinner = false

    @Volatile
    private var isHandlingScan = false

    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
    )

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->

            if (granted) {
                startCamera()
            } else {
                Toast.makeText(
                    this,
                    "Camera permission required",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        spinnerLens = findViewById(R.id.spinnerLens)
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)
        statusText = findViewById(R.id.statusText)

        cameraExecutor = Executors.newSingleThreadExecutor()

        btnSwitchCamera.setOnClickListener {
            switchCamera()
        }

        spinnerLens.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {

                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    if (isUpdatingSpinner || isFrontCamera) return
                    if (position !in backLenses.indices) return

                    bindUseCases()
                }

                override fun onNothingSelected(
                    parent: AdapterView<*>?
                ) {}
            }

        if (
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // CAMERA START

    private fun startCamera() {

        val future = ProcessCameraProvider.getInstance(this)

        future.addListener({

            try {
                cameraProvider = future.get()

                discoverCameras()
                setupLensSpinner()
                updateControls()

                if (backLenses.isNotEmpty()) {
                    bindUseCases()
                } else {
                    statusText.text =
                        "Ultra-wide camera not exposed to CameraX"
                }

            } catch (e: Exception) {

                Log.e(TAG, "Camera initialization failed", e)

                Toast.makeText(
                    this,
                    "Camera initialization failed",
                    Toast.LENGTH_LONG
                ).show()
            }

        }, ContextCompat.getMainExecutor(this))
    }

    // DISCOVER ONLY ULTRA-WIDE AND FRONT

    private fun discoverCameras() {

        backLenses.clear()
        frontSelector = null

        val provider = cameraProvider ?: return

        for (info in provider.availableCameraInfos) {

            try {

                val camera2 = Camera2CameraInfo.from(info)
                val cameraId = camera2.cameraId

                val facing = camera2.getCameraCharacteristic(
                    CameraCharacteristics.LENS_FACING
                )

                // FRONT CAMERA

                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {

                    if (frontSelector == null) {
                        frontSelector = createSelector(
                            cameraId,
                            CameraSelector.LENS_FACING_FRONT
                        )
                    }

                    continue
                }

                if (facing != CameraCharacteristics.LENS_FACING_BACK) {
                    continue
                }

                // SENSOR RESOLUTION

                val pixelArray = camera2.getCameraCharacteristic(
                    CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE
                ) ?: continue

                val megapixels =
                    pixelArray.width.toLong() *
                    pixelArray.height.toLong() / 1_000_000.0

                val focalLengths = camera2.getCameraCharacteristic(
                    CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
                )

                val focal = focalLengths?.firstOrNull() ?: continue

                Log.d(
                    TAG,
                    "Camera ID=$cameraId MP=$megapixels Focal=$focal"
                )

                // APPROXIMATELY 8MP ULTRA-WIDE ONLY

                if (megapixels !in 6.5..10.0) {
                    continue
                }

                backLenses.add(
                    LensOption(
                        cameraId = cameraId,
                        selector = createSelector(
                            cameraId,
                            CameraSelector.LENS_FACING_BACK
                        ),
                        megapixels = megapixels,
                        label = "Ultra-wide 8MP"
                    )
                )

                Log.d(TAG, "Ultra-wide detected: $cameraId")

            } catch (e: Exception) {
                Log.e(TAG, "Camera discovery error", e)
            }
        }

        // Do not silently fall back to the blurry main camera.
        if (backLenses.isEmpty()) {
            Log.e(TAG, "No exposed 8MP Ultra-wide camera found")
        }
    }

    private fun createSelector(
        cameraId: String,
        facing: Int
    ): CameraSelector {

        return CameraSelector.Builder()
            .requireLensFacing(facing)
            .addCameraFilter { infos ->

                infos.filter {
                    Camera2CameraInfo.from(it).cameraId == cameraId
                }
            }
            .build()
    }

    // LENS SPINNER

    private fun setupLensSpinner() {

        val labels = if (backLenses.isEmpty()) {
            listOf("Ultra-wide unavailable")
        } else {
            backLenses.map { it.label }
        }

        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            labels
        )

        adapter.setDropDownViewResource(
            android.R.layout.simple_spinner_dropdown_item
        )

        isUpdatingSpinner = true

        spinnerLens.adapter = adapter
        spinnerLens.setSelection(0)

        spinnerLens.isEnabled = false

        isUpdatingSpinner = false
    }

    // FRONT / BACK SWITCH

    private fun switchCamera() {

        if (isFrontCamera) {

            if (backLenses.isEmpty()) {
                Toast.makeText(
                    this,
                    "Ultra-wide camera unavailable",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }

            isFrontCamera = false

        } else {

            if (frontSelector == null) {
                Toast.makeText(
                    this,
                    "Front camera not available",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }

            isFrontCamera = true
        }

        isHandlingScan = false

        updateControls()
        bindUseCases()
    }

    private fun updateControls() {

        btnSwitchCamera.text = if (isFrontCamera) {
            "Switch to Ultra-wide"
        } else {
            "Switch to Front Camera"
        }

        spinnerLens.isEnabled = false
    }

    // PREVIEW + ANALYSIS

    private fun bindUseCases() {

        val provider = cameraProvider ?: return

        val selector = if (isFrontCamera) {
            frontSelector ?: return
        } else {
            backLenses.firstOrNull()?.selector ?: run {
                statusText.text = "Ultra-wide camera unavailable"
                return
            }
        }

        provider.unbindAll()

        val preview = Preview.Builder()
            .build()
            .also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(
                ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
            )
            .build()

        analysis.setAnalyzer(cameraExecutor) { imageProxy ->
            analyzeFrame(imageProxy)
        }

        try {

            provider.bindToLifecycle(
                this,
                selector,
                preview,
                analysis
            )

            isHandlingScan = false

            statusText.text = if (isFrontCamera) {
                "Front camera active"
            } else {
                "Ultra-wide camera active - Scan QR"
            }

        } catch (e: Exception) {

            Log.e(TAG, "Camera binding failed", e)

            statusText.text = "Camera start failed"

            Toast.makeText(
                this,
                "Camera error: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // QR ANALYSIS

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

        val inputImage = InputImage.fromMediaImage(
            mediaImage,
            imageProxy.imageInfo.rotationDegrees
        )

        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->

                val value = barcodes.firstOrNull {
                    !it.rawValue.isNullOrBlank()
                }?.rawValue

                if (value != null && !isHandlingScan) {

                    isHandlingScan = true

                    runOnUiThread {
                        handleScannedValue(value)
                    }
                }
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "QR scan failed", e)
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    // QR RESULT

    private fun handleScannedValue(raw: String) {

        statusText.text = "QR detected"

        val uri = Uri.parse(raw)

        val isUpi =
            raw.startsWith("upi://", true) ||
            uri.scheme.equals("upi", true)

        if (isUpi) {

            openPaymentChooser(raw)

        } else if (
            raw.startsWith("http://", true) ||
            raw.startsWith("https://", true)
        ) {

            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, uri)
                )
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "Link app not found",
                    Toast.LENGTH_SHORT
                ).show()
            }

            resumeScanningAfterDelay()

        } else {

            Toast.makeText(
                this,
                "Not a UPI payment QR",
                Toast.LENGTH_SHORT
            ).show()

            resumeScanningAfterDelay()
        }
    }

    // UPI CHOOSER

    private fun openPaymentChooser(upiUri: String) {

        try {

            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse(upiUri)
            )

            startActivity(
                Intent.createChooser(
                    intent,
                    "Payment app chuno"
                )
            )

        } catch (e: ActivityNotFoundException) {

            Toast.makeText(
                this,
                "UPI app not installed",
                Toast.LENGTH_LONG
            ).show()
        }

        resumeScanningAfterDelay()
    }

    private fun resumeScanningAfterDelay() {

        previewView.postDelayed({

            if (!isDestroyed) {
                isHandlingScan = false
                statusText.text = "QR code ko frame ke andar laayein"
            }

        }, 2500)
    }

    override fun onDestroy() {
        super.onDestroy()

        cameraProvider?.unbindAll()

        cameraExecutor.shutdown()
        scanner.close()
    }

    companion object {
        private const val TAG = "QRLensPay"
    }
}
