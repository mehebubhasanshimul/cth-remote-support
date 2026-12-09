package com.mehebub.remotesupport

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap
import kotlin.math.abs

/**
 * In-app QR scanner (Camera2 preview + ZXing decode).
 * Returns the raw QR text in the "qr_text" extra. Camera permission is
 * requested explicitly; Android shows its camera indicator while scanning.
 */
class QrScannerActivity : Activity() {

    private lateinit var textureView: TextureView
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewWidth = 1280
    private var previewHeight = 720
    private var sensorOrientation = 90
    private var torchOn = false
    @Volatile private var finished = false
    @Volatile private var decoding = false
    private var lastDecodeMs = 0L

    private val reader = MultiFormatReader().apply {
        val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
        hints[DecodeHintType.TRY_HARDER] = true
        hints[DecodeHintType.POSSIBLE_FORMATS] =
            listOf(com.google.zxing.BarcodeFormat.QR_CODE)
        setHints(hints)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        textureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        val title = TextView(this).apply {
            text = "বাসার ফোনের QR কোডের দিকে ক্যামেরা ধরুন"
            textSize = 19f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#CC0D0E26"))
            setPadding(24, 28, 24, 28)
            layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP)
        }
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#CC0D0E26"))
            setPadding(16, 16, 16, 24)
            layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        }
        fun barButton(text: String, onClick: () -> Unit): Button = Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(6, 0, 6, 0)
            }
            setOnClickListener { onClick() }
        }
        bottomBar.addView(barButton("🔦 টর্চ") { toggleTorch() })
        bottomBar.addView(barButton("✕ বাতিল") { finish() })
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(textureView)
            addView(title)
            addView(bottomBar)
        })
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                maybeStartCamera()
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
    }

    override fun onResume() {
        super.onResume()
        startThread()
        if (textureView.isAvailable) maybeStartCamera()
    }

    override fun onPause() {
        closeCamera()
        stopThread()
        super.onPause()
    }

    private fun startThread() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("qr-camera").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
    }

    private fun stopThread() {
        try { cameraThread?.quitSafely(); cameraThread?.join(500) } catch (e: Exception) { /* ignore */ }
        cameraThread = null
        cameraHandler = null
    }

    private fun maybeStartCamera() {
        if (finished || cameraDevice != null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        openCamera()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                if (textureView.isAvailable) openCamera()
            } else {
                setResult(RESULT_CANCELED, Intent().putExtra("qr_error", "camera_denied"))
                finish()
            }
        }
    }

    private fun openCamera() {
        try {
            val manager = getSystemService(CameraManager::class.java)
            var cameraId: String? = null
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
                ) {
                    cameraId = id
                    sensorOrientation =
                        chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
                    val chosen = sizes?.filter { it.width in 640..1920 }
                        ?.minByOrNull { abs(it.width - 1280) + abs(it.height - 720) }
                    if (chosen != null) {
                        previewWidth = chosen.width
                        previewHeight = chosen.height
                    }
                    break
                }
            }
            val id = cameraId ?: manager.cameraIdList.firstOrNull() ?: run { finish(); return }
            @Suppress("MissingPermission")
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createSession()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }
            }, cameraHandler)
        } catch (e: Exception) {
            finish()
        }
    }

    private fun createSession() {
        val camera = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewWidth, previewHeight)
        val previewSurface = Surface(texture)
        imageReader = ImageReader.newInstance(
            previewWidth, previewHeight, ImageFormat.YUV_420_888, 2
        ).apply {
            setOnImageAvailableListener({ readerInstance ->
                val image = try { readerInstance.acquireLatestImage() } catch (e: Exception) { null }
                if (image != null) {
                    try { decodeImage(image) } finally { image.close() }
                }
            }, cameraHandler)
        }
        try {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(previewSurface, imageReader!!.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        startPreview(previewSurface)
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) { finish() }
                },
                cameraHandler
            )
        } catch (e: Exception) {
            finish()
        }
    }

    private fun startPreview(previewSurface: Surface) {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                imageReader?.surface?.let { addTarget(it) }
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.FLASH_MODE,
                    if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            }
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) { /* ignore */ }
    }

    private fun toggleTorch() {
        torchOn = !torchOn
        val texture = textureView.surfaceTexture ?: return
        startPreview(Surface(texture))
    }

    private fun decodeImage(image: android.media.Image) {
        if (finished || decoding) return
        val now = System.currentTimeMillis()
        if (now - lastDecodeMs < 120L) return
        lastDecodeMs = now
        decoding = true
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height
            val luminance = ByteArray(width * height)
            if (rowStride == width) {
                buffer.get(luminance, 0, minOf(luminance.size, buffer.remaining()))
            } else {
                val row = ByteArray(rowStride)
                for (y in 0 until height) {
                    val remaining = buffer.remaining()
                    if (remaining <= 0) break
                    val toRead = minOf(rowStride, remaining)
                    buffer.get(row, 0, toRead)
                    System.arraycopy(row, 0, luminance, y * width, minOf(width, toRead))
                }
            }
            // Try upright first, then rotated variants (portrait phones).
            val displayRotation = try {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.rotation
            } catch (e: Exception) { Surface.ROTATION_0 }
            val rotationDegrees = when (displayRotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val needed = (sensorOrientation - rotationDegrees + 360) % 360
            val candidates = listOf(needed, 0, 90, 270).distinct()
            for (degrees in candidates) {
                val (data, w, h) = rotate(luminance, width, height, degrees)
                val source = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
                try {
                    val result = reader.decodeWithState(BinaryBitmap(HybridBinarizer(source)))
                    val text = result.text
                    if (!text.isNullOrBlank()) {
                        finished = true
                        runOnUiThread {
                            setResult(RESULT_OK, Intent().putExtra("qr_text", text))
                            finish()
                        }
                        return
                    }
                } catch (e: Exception) {
                    // Not found in this orientation; try next.
                } finally {
                    reader.reset()
                }
            }
        } catch (e: Exception) {
            // Ignore frame errors; next frame will retry.
        } finally {
            decoding = false
        }
    }

    private fun rotate(data: ByteArray, width: Int, height: Int, degrees: Int): Triple<ByteArray, Int, Int> {
        if (degrees == 0) return Triple(data, width, height)
        val out = ByteArray(data.size)
        when (degrees) {
            90 -> {
                for (y in 0 until height) for (x in 0 until width) {
                    out[x * height + (height - 1 - y)] = data[y * width + x]
                }
                return Triple(out, height, width)
            }
            180 -> {
                for (i in data.indices) out[data.size - 1 - i] = data[i]
                return Triple(out, width, height)
            }
            270 -> {
                for (y in 0 until height) for (x in 0 until width) {
                    out[(width - 1 - x) * height + y] = data[y * width + x]
                }
                return Triple(out, height, width)
            }
            else -> return Triple(data, width, height)
        }
    }

    private fun closeCamera() {
        try { captureSession?.close() } catch (e: Exception) { /* ignore */ }
        captureSession = null
        try { cameraDevice?.close() } catch (e: Exception) { /* ignore */ }
        cameraDevice = null
        try { imageReader?.close() } catch (e: Exception) { /* ignore */ }
        imageReader = null
    }

    companion object {
        private const val REQUEST_CAMERA = 21
    }
}
