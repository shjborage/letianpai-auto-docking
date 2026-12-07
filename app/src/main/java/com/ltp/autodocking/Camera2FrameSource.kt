package com.ltp.autodocking

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.FileOutputStream

/**
 * Direct Camera2 source (id="0", LENS_FACING_FRONT, 640x480 YUV_420_888)
 * bypassing CameraX's CameraValidator bug on GeeUI .d ROM.
 */
class Camera2FrameSource(
    private val context: Context,
    val width: Int = 640,
    val height: Int = 480
) {
    companion object {
        private const val TAG = "Camera2FrameSource"
    }

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null

    private val frameLock = Any()
    private var latestY: ByteArray? = null
    private var latestU: ByteArray? = null
    private var latestV: ByteArray? = null
    private var latestYRowStride = width
    private var latestUvRowStride = width / 2
    private var latestUvPixelStride = 1
    private var frameCount = 0L

    var onYFrame: ((yData: ByteArray, w: Int, h: Int, frameSeq: Long) -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture?) {
        stop()
        val thread = HandlerThread("Cam2Thread").apply { start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler

        val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                processImage(img)
            } finally {
                img.close()
            }
        }, handler)
        imageReader = reader

        if (surfaceTexture != null) {
            surfaceTexture.setDefaultBufferSize(width, height)
            previewSurface = Surface(surfaceTexture)
        }

        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = cm.cameraIdList.firstOrNull() ?: "0"
        Log.i(TAG, "Opening Camera2 id=$camId (${width}x${height})")
        cm.openCamera(camId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                createSession(camera)
            }

            override fun onDisconnected(camera: CameraDevice) {
                Log.w(TAG, "Camera disconnected")
                camera.close()
                cameraDevice = null
            }

            override fun onError(camera: CameraDevice, error: Int) {
                Log.e(TAG, "Camera error: $error")
                camera.close()
                cameraDevice = null
            }
        }, handler)
    }

    private fun createSession(camera: CameraDevice) {
        val targets = mutableListOf<Surface>()
        imageReader?.surface?.let { targets.add(it) }
        previewSurface?.let { targets.add(it) }

        @Suppress("DEPRECATION")
        camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                try {
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        targets.forEach { addTarget(it) }
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    }
                    session.setRepeatingRequest(req.build(), null, cameraHandler)
                    Log.i(TAG, "Camera2 streaming started")
                } catch (e: Exception) {
                    Log.e(TAG, "setRepeatingRequest failed", e)
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "Camera2 configure failed")
            }
        }, cameraHandler)
    }

    private fun processImage(img: Image) {
        val yPlane = img.planes[0]
        val uPlane = img.planes[1]
        val vPlane = img.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yBytes = ByteArray(yBuf.remaining()).also { yBuf.get(it) }
        val uBytes = ByteArray(uBuf.remaining()).also { uBuf.get(it) }
        val vBytes = ByteArray(vBuf.remaining()).also { vBuf.get(it) }

        // Compact Y plane for vision consumers
        val compactY = ByteArray(width * height)
        val yStride = yPlane.rowStride
        for (row in 0 until height) {
            System.arraycopy(yBytes, row * yStride, compactY, row * width, width)
        }

        val seq: Long
        synchronized(frameLock) {
            latestY = yBytes
            latestU = uBytes
            latestV = vBytes
            latestYRowStride = yStride
            latestUvRowStride = uPlane.rowStride
            latestUvPixelStride = uPlane.pixelStride
            frameCount++
            seq = frameCount
        }
        onYFrame?.invoke(compactY, width, height, seq)
    }

    /**
     * Saves the latest color RGB frame as PNG for offline HouseBoltDetector dataset/tuning.
     */
    fun saveLatestPng(outFile: File): Boolean {
        val y: ByteArray
        val u: ByteArray
        val v: ByteArray
        val yStride: Int
        val uvRowStride: Int
        val uvPixStride: Int
        synchronized(frameLock) {
            y = latestY ?: return false
            u = latestU ?: return false
            v = latestV ?: return false
            yStride = latestYRowStride
            uvRowStride = latestUvRowStride
            uvPixStride = latestUvPixelStride
        }

        val argb = IntArray(width * height)
        for (row in 0 until height) {
            val yRowOff = row * yStride
            val uvRowOff = (row shr 1) * uvRowStride
            for (col in 0 until width) {
                val yVal = y[yRowOff + col].toInt() and 0xFF
                val uvIdx = uvRowOff + (col shr 1) * uvPixStride
                val uVal = (u[uvIdx].toInt() and 0xFF) - 128
                val vVal = (v[uvIdx].toInt() and 0xFF) - 128

                var r = (yVal + 1.370705f * vVal).toInt()
                var g = (yVal - 0.337633f * uVal - 0.698001f * vVal).toInt()
                var b = (yVal + 1.732446f * uVal).toInt()
                r = r.coerceIn(0, 255)
                g = g.coerceIn(0, 255)
                b = b.coerceIn(0, 255)
                argb[row * width + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val bmp = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
        return try {
            outFile.parentFile?.mkdirs()
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            bmp.recycle()
            Log.i(TAG, "Saved capture: ${outFile.absolutePath}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save capture", e)
            bmp.recycle()
            false
        }
    }

    fun stop() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(500)
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null
    }
}
