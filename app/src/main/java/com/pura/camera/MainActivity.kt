package com.pura.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var manager: CameraManager
    private lateinit var textureView: TextureView
    private lateinit var frame: FrameLayout
    private lateinit var info: TextView
    private lateinit var rawBtn: Button

    private var facingBack = true
    private var wantRaw = false
    private var useRaw = false
    private var rawSupported = false
    private var askedPermission = false

    private var chars: CameraCharacteristics? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var previewSize = Size(1440, 1080)

    private var bgThread: HandlerThread? = null
    private var bg: Handler? = null

    @Volatile private var capturing = false
    private var pendingJpeg: Image? = null
    private var pendingRaw: Image? = null
    private var pendingResult: TotalCaptureResult? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = getSystemService(CAMERA_SERVICE) as CameraManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        info = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 11f
            setPadding(24, 16, 24, 16)
        }
        frame = FrameLayout(this)
        textureView = TextureView(this)
        frame.addView(
            textureView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { openCamera() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        val switchBtn = Button(this).apply {
            text = "Virar"
            setOnClickListener { facingBack = !facingBack; openCamera() }
        }
        val shutterBtn = Button(this).apply {
            text = "Capturar"
            setOnClickListener { capture() }
        }
        rawBtn = Button(this).apply {
            setOnClickListener { wantRaw = !wantRaw; openCamera() }
        }
        updateRawBtn()

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 32)
            addView(switchBtn)
            addView(shutterBtn)
            addView(rawBtn)
        }

        root.addView(info, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        startBg()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!askedPermission) {
                askedPermission = true
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            }
            return
        }
        if (textureView.isAvailable) openCamera()
    }

    override fun onPause() {
        closeCamera()
        stopBg()
        super.onPause()
    }

    private fun startBg() {
        if (bgThread != null) return
        bgThread = HandlerThread("camera-bg").also {
            it.start()
            bg = Handler(it.looper)
        }
    }

    private fun stopBg() {
        bgThread?.quitSafely()
        bgThread = null
        bg = null
    }

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun updateRawBtn() {
        rawBtn.text = when {
            !rawSupported && wantRaw -> "RAW: indisponível"
            wantRaw -> "RAW: ON"
            else -> "RAW: OFF"
        }
    }

    private fun has(key: CameraCharacteristics.Key<IntArray>, value: Int): Boolean =
        chars?.get(key)?.contains(value) == true

    private fun yn(b: Boolean) = if (b) "sim" else "não"

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        closeCamera()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val handler = bg ?: return

        val want = if (facingBack) CameraMetadata.LENS_FACING_BACK else CameraMetadata.LENS_FACING_FRONT
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want
        }
        if (id == null) { toast("Câmera não encontrada"); return }

        val c = manager.getCameraCharacteristics(id)
        chars = c
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return

        val jpegSize = map.getOutputSizes(ImageFormat.JPEG)
            .maxByOrNull { it.width.toLong() * it.height } ?: return

        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
        rawSupported = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
            rawSizes != null && rawSizes.isNotEmpty()
        useRaw = wantRaw && rawSupported

        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
        val ratio = jpegSize.width.toFloat() / jpegSize.height
        previewSize = previewSizes
            .filter { it.width <= 1920 && Math.abs(it.width.toFloat() / it.height - ratio) < 0.02f }
            .maxByOrNull { it.width * it.height }
            ?: previewSizes.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height }
            ?: previewSizes[0]

        jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2).also { r ->
            r.setOnImageAvailableListener({ reader ->
                pendingJpeg = reader.acquireNextImage()
                trySave()
            }, handler)
        }
        if (useRaw) {
            val rawSize = rawSizes.maxByOrNull { it.width.toLong() * it.height }!!
            rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).also { r ->
                r.setOnImageAvailableListener({ reader ->
                    pendingRaw = reader.acquireNextImage()
                    trySave()
                }, handler)
            }
        }

        val nr = has(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        val edge = has(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CameraMetadata.EDGE_MODE_OFF)
        val aberr = has(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF)
        runOnUiThread {
            info.text = "Câmera ${if (facingBack) "traseira" else "frontal"} (id $id) · JPEG ${jpegSize.width}x${jpegSize.height}\n" +
                "RAW/DNG: ${yn(rawSupported)} · ruído OFF: ${yn(nr)} · nitidez OFF: ${yn(edge)} · aberração OFF: ${yn(aberr)}"
            updateRawBtn()
            val w = frame.width
            if (w > 0) {
                val h = (w * previewSize.width.toFloat() / previewSize.height).toInt()
                textureView.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
            }
            textureView.scaleX = if (facingBack) 1f else -1f
        }

        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                device = d
                createSession(d)
            }
            override fun onDisconnected(d: CameraDevice) {
                d.close()
                device = null
            }
            override fun onError(d: CameraDevice, error: Int) {
                d.close()
                device = null
                toast("Erro da câmera: $error")
            }
        }, handler)
    }

    private fun createSession(d: CameraDevice) {
        val tex = textureView.surfaceTexture ?: return
        val jr = jpegReader ?: return
        tex.setDefaultBufferSize(previewSize.width, previewSize.height)
        val previewSurface = Surface(tex)
        val targets = mutableListOf(previewSurface, jr.surface)
        if (useRaw) rawReader?.let { targets.add(it.surface) }

        @Suppress("DEPRECATION")
        d.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(previewSurface)
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                s.setRepeatingRequest(req.build(), null, bg)
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                toast("Falha ao configurar a sessão da câmera")
            }
        }, bg)
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        pendingJpeg = null; pendingRaw = null; pendingResult = null
        capturing = false
    }

    private fun applyClean(b: CaptureRequest.Builder) {
        if (has(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CameraMetadata.NOISE_REDUCTION_MODE_OFF))
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        if (has(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CameraMetadata.EDGE_MODE_OFF))
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        if (has(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF))
            b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF)
        if (has(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, CameraMetadata.HOT_PIXEL_MODE_OFF))
            b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_OFF)
        if (has(CameraCharacteristics.SHADING_AVAILABLE_MODES, CameraMetadata.SHADING_MODE_OFF))
            b.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_OFF)
    }

    private fun sensorOrientation(): Int = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    private fun capture() {
        val d = device ?: return
        val s = session ?: return
        val jr = jpegReader ?: return
        if (capturing) return
        capturing = true
        pendingJpeg = null; pendingRaw = null; pendingResult = null

        val builder = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(jr.surface)
            if (useRaw) rawReader?.let { addTarget(it.surface) }
            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation())
            applyClean(this)
        }

        s.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
            ) {
                pendingResult = result
                trySave()
            }
            override fun onCaptureFailed(
                session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure
            ) {
                pendingJpeg?.close(); pendingRaw?.close()
                pendingJpeg = null; pendingRaw = null; pendingResult = null
                capturing = false
                toast("Falha na captura")
            }
        }, bg)
    }

    private fun trySave() {
        val jpeg = pendingJpeg ?: return
        val result = pendingResult ?: return
        if (useRaw && pendingRaw == null) return
        val raw = pendingRaw
        val c = chars ?: return
        pendingJpeg = null; pendingRaw = null; pendingResult = null

        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val buf = jpeg.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            save("PURA_$stamp.jpg", "image/jpeg") { it.write(bytes) }

            if (raw != null) {
                val dng = DngCreator(c, result)
                dng.setOrientation(
                    when (sensorOrientation()) {
                        90 -> 6
                        180 -> 3
                        270 -> 8
                        else -> 1
                    }
                )
                save("PURA_$stamp.dng", "image/x-adobe-dng") { dng.writeImage(it, raw) }
                dng.close()
            }
            toast("Salvo em Pictures/CameraPura")
        } catch (e: Exception) {
            toast("Erro ao salvar: ${e.message}")
        } finally {
            jpeg.close()
            raw?.close()
            capturing = false
        }
    }

    private fun save(name: String, mime: String, write: (OutputStream) -> Unit) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/CameraPura")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("O MediaStore recusou o arquivo $name")
        contentResolver.openOutputStream(uri)?.use { write(it) }
    }
}
