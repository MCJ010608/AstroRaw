package com.astroraw.astroraw

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private var stacker: AstroStacker? = null
    private val CAMERA_PERMISSION_CODE = 100
    private lateinit var textureView: TextureView
    private lateinit var astroButton: Button
    private lateinit var statusText: TextView
    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var cameraId: String = ""
    private var imageReader: ImageReader? = null

    private val iso: Int = 1600
    private val exposureNanos: Long = 10_000_000_000L
    private val totalFrames: Int = 5
    private var framesCaptured: Int = 0
    private var sessionFolder: File? = null
    private var isCapturing = false

    private var lastCaptureResult: TotalCaptureResult? = null
    private var characteristics: CameraCharacteristics? = null
    private var pendingImage: Image? = null
    private var pendingImageSave: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Keep the screen on while the app is open, so a capture never gets cut off
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        textureView = findViewById(R.id.textureView)
        astroButton = findViewById(R.id.astroButton)
        statusText = findViewById(R.id.statusText)
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager

        astroButton.setOnClickListener {
            if (!isCapturing) startAstroCapture()
            else Toast.makeText(this, "Capture in progress", Toast.LENGTH_SHORT).show()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_CODE)
        }
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (textureView.isAvailable) openCamera()
        else textureView.surfaceTextureListener = surfaceTextureListener
    }

    override fun onPause() {
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        backgroundThread?.join()
        backgroundThread = null
        backgroundHandler = null
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { openCamera() }
        override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
    }

    private fun getMainRearCameraId(): String {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            if (facing == CameraCharacteristics.LENS_FACING_BACK &&
                caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true) {
                return id
            }
        }
        return cameraManager.cameraIdList[0]
    }

    private fun openCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) return
        try {
            cameraId = getMainRearCameraId()
            characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val map = characteristics!!.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
            val rawSize: Size = rawSizes?.maxByOrNull { it.width.toLong() * it.height } ?: Size(4080, 3060)

            imageReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 3)
            imageReader!!.setOnImageAvailableListener(onImageAvailable, backgroundHandler)

            cameraManager.openCamera(cameraId, stateCallback, backgroundHandler)
        } catch (e: Exception) { e.printStackTrace() }
    }

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) { cameraDevice = camera; createCameraPreview() }
        override fun onDisconnected(camera: CameraDevice) { camera.close(); cameraDevice = null }
        override fun onError(camera: CameraDevice, error: Int) { camera.close(); cameraDevice = null }
    }

    private fun createCameraPreview() {
        try {
            val texture = textureView.surfaceTexture!!
            texture.setDefaultBufferSize(1920, 1080)
            val surface = Surface(texture)
            val builder = cameraDevice!!.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surface)
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

            cameraDevice!!.createCaptureSession(listOf(surface, imageReader!!.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        session.setRepeatingRequest(builder.build(), null, backgroundHandler)
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                }, backgroundHandler)
        } catch (e: Exception) { e.printStackTrace() }
    }

    private fun startAstroCapture() {
        isCapturing = true
        framesCaptured = 0
        val baseDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "AstroRAW")
        baseDir.mkdirs()
        sessionFolder = File(baseDir, "astro_${System.currentTimeMillis()}").apply { mkdirs() }
        runOnUiThread { statusText.text = "CAPTURING 0/$totalFrames" }
        captureNextFrame()
    }

    private fun captureNextFrame() {
        try {
            val builder = cameraDevice!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(imageReader!!.surface)
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNanos)

            captureSession!!.capture(builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session: CameraCaptureSession,
                                                    request: CaptureRequest,
                                                    result: TotalCaptureResult) {
                        lastCaptureResult = result
                        pendingImageSave = true
                        trySaveIfReady()
                    }
                }, backgroundHandler)
        } catch (e: Exception) {
            e.printStackTrace()
            isCapturing = false
            runOnUiThread { statusText.text = "ERROR" }
        }
    }

    private val onImageAvailable = ImageReader.OnImageAvailableListener { reader ->
        pendingImage?.close()
        pendingImage = reader.acquireNextImage()
        trySaveIfReady()
    }

    @Synchronized
    private fun trySaveIfReady() {
        val img = pendingImage
        val result = lastCaptureResult
        val chars = characteristics
        if (img != null && result != null && chars != null && pendingImageSave && isCapturing) {
            // Save DNG to disk
            saveDngImage(img, framesCaptured, result, chars)

            // Stack in memory
            if (stacker == null) {
                stacker = AstroStacker(img.width, img.height)
            }
            stacker!!.addFrame(img, result, chars)

            img.close()
            pendingImage = null
            pendingImageSave = false
            lastCaptureResult = null
            framesCaptured++
            runOnUiThread { statusText.text = "CAPTURING $framesCaptured/$totalFrames" }
            if (framesCaptured < totalFrames) {
                captureNextFrame()
            } else {
                isCapturing = false
                runOnUiThread { statusText.text = "STACKING..." }
                backgroundHandler?.post {
                    val success = stacker!!.saveResults(sessionFolder!!)
                    stacker!!.release()
                    stacker = null
                    runOnUiThread {
                        if (success) {
                            statusText.text = "DONE"
                            Toast.makeText(this, "Saved JPEG + TIFF to: ${sessionFolder?.absolutePath}", Toast.LENGTH_LONG).show()
                        } else {
                            statusText.text = "STACKING FAILED"
                        }
                    }
                }
            }
        }
    }

    private fun saveDngImage(image: Image, index: Int, result: TotalCaptureResult, chars: CameraCharacteristics) {
        try {
            val dngCreator = DngCreator(chars, result)
            val file = File(sessionFolder, "frame_${index.toString().padStart(3, '0')}.dng")
            FileOutputStream(file).use { dngCreator.writeImage(it, image) }
            dngCreator.close()
        } catch (e: Exception) { e.printStackTrace() }
    }

    private fun closeCamera() {
        captureSession?.close(); captureSession = null
        cameraDevice?.close(); cameraDevice = null
        imageReader?.close(); imageReader = null
    }
}