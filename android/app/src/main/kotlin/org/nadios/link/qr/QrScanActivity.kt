package org.nadios.link.qr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean
import org.nadios.link.model.LinkJson
import org.nadios.link.ui.theme.NadiTheme

/**
 * Pure Camera2 + ZXing QR scanner (zero Google Play Services dependency) returning a decoded
 * `nadi-link://pair?v=2&...` URI or allowing manual URI input fallback.
 */
class QrScanActivity : ComponentActivity() {
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var activeSurfaceTexture: SurfaceTexture? = null
    private val found = AtomicBoolean(false)

    private val hasPermissionState = mutableStateOf(false)

    private val qrReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPermissionState.value = granted
        if (granted) {
            activeSurfaceTexture?.let { startCamera(it) }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hasPermissionState.value = checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

        if (!hasPermissionState.value) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }

        setContent {
            NadiTheme {
                var showManualDialog by remember { mutableStateOf(false) }
                var manualUri by remember { mutableStateOf("") }
                var manualError by remember { mutableStateOf<String?>(null) }

                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text("Scan Nadi Link QR") },
                            navigationIcon = {
                                IconButton(onClick = { finish() }) {
                                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                                }
                            },
                        )
                    },
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                    ) {
                        if (hasPermissionState.value) {
                            AndroidView(
                                factory = { ctx ->
                                    TextureView(ctx).apply {
                                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                                activeSurfaceTexture = st
                                                startCamera(st)
                                            }
                                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                                activeSurfaceTexture = null
                                                closeCamera()
                                                return true
                                            }
                                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                            )

                            Box(
                                modifier = Modifier
                                    .size(250.dp)
                                    .align(Alignment.Center)
                                    .border(
                                        width = 3.dp,
                                        color = MaterialTheme.colorScheme.primary,
                                        shape = RoundedCornerShape(24.dp),
                                    ),
                            )
                        } else {
                            Column(
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(24.dp),
                            ) {
                                Text(
                                    text = "Camera permission is needed to scan the desktop QR code.",
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Spacer(Modifier.height(12.dp))
                                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                                    Text("Grant Camera Permission")
                                }
                            }
                        }

                        Row(
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.BottomCenter)
                                .padding(20.dp),
                        ) {
                            OutlinedButton(onClick = { showManualDialog = true }) {
                                Text("Paste Pair URI Manually")
                            }
                        }
                    }

                    if (showManualDialog) {
                        AlertDialog(
                            onDismissRequest = { showManualDialog = false },
                            title = { Text("Enter Nadi Link QR URI") },
                            text = {
                                Column {
                                    OutlinedTextField(
                                        value = manualUri,
                                        onValueChange = {
                                            manualUri = it
                                            manualError = null
                                        },
                                        label = { Text("nadi-link://pair?v=2&...") },
                                        singleLine = true,
                                        isError = manualError != null,
                                    )
                                    if (manualError != null) {
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            text = manualError!!,
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        val cleaned = manualUri.trim()
                                        if (LinkJson.isValidPairQrUri(cleaned)) {
                                            finishWithUri(cleaned)
                                        } else {
                                            manualError = "Invalid nadi-link://pair v2 URI"
                                        }
                                    },
                                ) {
                                    Text("Pair")
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showManualDialog = false }) {
                                    Text("Cancel")
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCamera(surfaceTexture: SurfaceTexture) {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        if (cameraDevice != null) return

        val thread = HandlerThread("nadi-qr-cam").also { it.start() }
        bgThread = thread
        val handler = Handler(thread.looper)
        bgHandler = handler

        val cm = getSystemService(CameraManager::class.java) ?: return
        val camId = cm.cameraIdList.firstOrNull { id ->
            val facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            facing == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull() ?: return

        surfaceTexture.setDefaultBufferSize(1280, 720)
        val previewSurface = Surface(surfaceTexture)
        val reader = ImageReader.newInstance(1280, 720, ImageFormat.YUV_420_888, 2)
        imageReader = reader

        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (found.get()) return@setOnImageAvailableListener
                val yPlane = img.planes[0]
                val buf = yPlane.buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                val source = PlanarYUVLuminanceSource(
                    bytes,
                    img.width,
                    img.height,
                    0,
                    0,
                    img.width,
                    img.height,
                    false,
                )
                val bitmap = BinaryBitmap(HybridBinarizer(source))
                val res = runCatching { qrReader.decodeWithState(bitmap) }.getOrNull()
                    ?.also { qrReader.reset() }
                    ?: run {
                        qrReader.reset()
                        null
                    }
                val text = res?.text?.trim().orEmpty()
                if (LinkJson.isValidPairQrUri(text) && found.compareAndSet(false, true)) {
                    runOnUiThread { finishWithUri(text) }
                }
            } finally {
                img.close()
            }
        }, handler)

        runCatching {
            cm.openCamera(
                camId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            addTarget(reader.surface)
                        }
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(previewSurface, reader.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    captureSession = session
                                    runCatching { session.setRepeatingRequest(req.build(), null, handler) }
                                }
                                override fun onConfigureFailed(session: CameraCaptureSession) {}
                            },
                            handler,
                        )
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        cameraDevice = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        cameraDevice = null
                    }
                },
                handler,
            )
        }
    }

    private fun finishWithUri(uri: String) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_URI, uri))
        finish()
    }

    private fun closeCamera() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { bgThread?.quitSafely() }
        bgThread = null
        bgHandler = null
    }

    override fun onDestroy() {
        closeCamera()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_QR_URI = "qr_uri"
    }
}
