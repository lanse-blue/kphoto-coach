package com.kphoto.coach.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.kphoto.coach.CameraAnalyzer
import com.kphoto.coach.YuvFrameConverter
import com.kphoto.coach.core.CameraValueMath
import kotlin.math.abs
import kotlin.math.roundToInt

/** Hardware facts read from [CameraCharacteristics]; drives pro-panel availability. */
data class CameraCapabilities(
    val cameraId: String,
    val lensFacing: Int,
    val sensorOrientation: Int,
    val hardwareLevel: Int,
    val manualSensorSupported: Boolean,
    val manualPostProcessingSupported: Boolean,
    val rawSupported: Boolean,
    val isoRange: IntRange?,
    val exposureTimeRangeNs: LongRange?,
    val evRange: IntRange?,
    val evStep: Float,
    val minFocusDistance: Float,
    val maxZoom: Float,
    val zoomRatioRange: ClosedFloatingPointRange<Float>?,
    val previewSize: Size,
    val analysisSize: Size,
    val photoSize: Size,
    val torchSupported: Boolean,
    val afModes: List<Int>,
    val awbModes: List<Int>
) {
    val hardwareLevelLabel: String
        get() = when (hardwareLevel) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "未知"
        }

    val manualExposureAvailable: Boolean
        get() = manualSensorSupported && isoRange != null && exposureTimeRangeNs != null

    val manualFocusAvailable: Boolean
        get() = minFocusDistance > 0f &&
            afModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF) &&
            afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)

    val manualWhiteBalanceAvailable: Boolean
        get() = manualPostProcessingSupported &&
            awbModes.contains(CaptureRequest.CONTROL_AWB_MODE_OFF)

    val zoomAvailable: Boolean get() = maxZoom > 1.001f
    val zoomMin: Float get() = zoomRatioRange?.start ?: 1f
    val zoomMax: Float get() = zoomRatioRange?.endInclusive ?: maxZoom
}

/** Complete state of the camera controls; future rules can drive this struct. */
data class CameraSettings(
    val proMode: Boolean = false,
    val manualExposure: Boolean = false,
    val iso: Int = 400,
    val shutterNs: Long = 33_333_333L,
    val ev: Float = 0f,
    val manualFocus: Boolean = false,
    val focusDistance: Float = 0f,
    val manualWhiteBalance: Boolean = false,
    val whiteBalanceKelvin: Int = 5500,
    val whiteBalanceTint: Float = 0f,
    val zoom: Float = 1f,
    val torch: Boolean = false
)

/**
 * Camera2 backend with a repeatable preview + YUV analysis session.
 *
 * The preview stream goes to a [TextureView] surface; analysis frames go to an
 * [ImageReader] and are converted to an upright bitmap before ML Kit runs.
 * All Camera2 state is confined to one HandlerThread.
 */
class Camera2Controller(
    context: Context,
    private val analyzer: CameraAnalyzer,
    private val onCapabilities: (CameraCapabilities) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "KPhotoCoach"
        private const val ANALYSIS_INTERVAL_MS = 90L
        private val IDENTITY_TRANSFORM = arrayOf(
            Rational(1, 1), Rational(0, 1), Rational(0, 1),
            Rational(0, 1), Rational(1, 1), Rational(0, 1),
            Rational(0, 1), Rational(0, 1), Rational(1, 1)
        )
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("Camera2Controller").apply { start() }
    private val handler = Handler(thread.looper)

    private var textureView: TextureView? = null
    private var previewSurfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var stillReader: ImageReader? = null
    private var pendingCapture: ((ByteArray) -> Unit)? = null
    private var pendingCaptureError: ((String) -> Unit)? = null
    private var cameraId: String? = null
    private var characteristics: CameraCharacteristics? = null
    private var capabilities: CameraCapabilities? = null
    private var rotationDegrees = 0
    private var displayRotationDegrees = 0
    private var previewSize: Size? = null
    private var analysisSize: Size? = null

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var opening = false
    private var running = false
    private var released = false
    private var lastAnalyzeAt = 0L

    @Volatile var settings: CameraSettings = CameraSettings()
        private set

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            opening = false
            if (!running || released) {
                camera.close()
                return
            }
            device = camera
            createSessionLocked()
        }

        override fun onDisconnected(camera: CameraDevice) {
            if (device === camera) {
                session?.close()
                session = null
                device = null
            }
            opening = false
            running = false
            camera.close()
            reportError("相机连接已断开")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            if (device === camera) {
                session?.close()
                session = null
                device = null
            }
            opening = false
            running = false
            camera.close()
            reportError("相机错误：${cameraErrorName(error)}")
        }

        override fun onClosed(camera: CameraDevice) {
            if (device === camera) {
                session = null
                device = null
            }
        }
    }

    private val sessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(captureSession: CameraCaptureSession) {
            if (!running || released || device == null) {
                captureSession.close()
                return
            }
            session = captureSession
            applySettingsLocked()
        }

        override fun onConfigureFailed(captureSession: CameraCaptureSession) {
            running = false
            reportError("无法创建相机预览会话")
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            val err = pendingCaptureError
            pendingCapture = null
            pendingCaptureError = null
            Log.w(TAG, "capture failed reason=${failure.reason}")
            if (err != null) {
                mainHandler.post { err("拍照失败（${failure.reason}）") }
            }
        }
    }

    /** Attaches the TextureView surface callbacks; call once from onCreate. */
    fun attach(view: TextureView) {
        textureView = view
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                attachSurface(st)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                // Preview bounds are managed by the activity; no-op.
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                // We own the Surface wrapper, so release it after the camera is torn down.
                detachSurface()
                return false
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                // no-op
            }
        }
    }

    /** Starts (or resumes) the camera session. Safe to call repeatedly. */
    fun start() {
        if (released || running) return
        running = true
        val view = textureView
        if (view == null) {
            running = false
            reportError("没有预览视图")
            return
        }
        displayRotationDegrees = when (view.display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val st = if (view.isAvailable) view.surfaceTexture else null
        if (st == null) {
            // onSurfaceTextureAvailable will attach once the surface exists.
            return
        }
        handler.post {
            if (!running || released) return@post
            try {
                openCameraLocked(st)
            } catch (t: Throwable) {
                Log.e(TAG, "openCamera failed", t)
                reportError("相机启动失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /** Closes the camera but keeps the TextureView listener for the next start(). */
    fun stop() {
        if (!running) return
        running = false
        handler.post { teardownCameraLocked(quit = false) }
    }

    /** Releases everything including the HandlerThread; call from onDestroy. */
    fun release() {
        if (released) return
        released = true
        running = false
        handler.post {
            teardownCameraLocked(quit = true)
            thread.quitSafely()
        }
        textureView?.surfaceTextureListener = null
        textureView = null
    }

    fun updateSettings(newSettings: CameraSettings) {
        settings = newSettings
        handler.post {
            if (!running || released) return@post
            if (session != null) applySettingsLocked()
        }
    }

    /** Takes one JPEG using the current [CameraSettings] and returns its bytes. */
    fun takePhoto(onCaptured: (ByteArray) -> Unit, onError: (String) -> Unit) {
        handler.post {
            if (!running || released) {
                mainHandler.post { onError("相机未就绪") }
                return@post
            }
            val dev = device
            val capSession = session
            val still = stillReader
            val caps = capabilities
            val chars = characteristics
            if (dev == null || capSession == null || still == null || caps == null || chars == null) {
                mainHandler.post { onError("相机未就绪") }
                return@post
            }
            if (pendingCapture != null) {
                mainHandler.post { onError("正在拍照，请稍候") }
                return@post
            }
            try {
                val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                builder.addTarget(still.surface)
                populateRequest(builder, settings, caps, chars)
                builder.set(CaptureRequest.JPEG_ORIENTATION, rotationDegrees)
                pendingCapture = onCaptured
                pendingCaptureError = onError
                capSession.capture(builder.build(), captureCallback, handler)
            } catch (t: Throwable) {
                pendingCapture = null
                pendingCaptureError = null
                Log.e(TAG, "takePhoto failed", t)
                mainHandler.post { onError("拍照失败：${t.message ?: t.javaClass.simpleName}") }
            }
        }
    }

    private fun attachSurface(st: SurfaceTexture) {
        handler.post {
            if (!running || released) return@post
            try {
                openCameraLocked(st)
            } catch (t: Throwable) {
                Log.e(TAG, "attachSurface failed", t)
                reportError("相机启动失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun detachSurface() {
        running = false
        handler.post {
            teardownCameraLocked(quit = false)
            releasePreviewSurfaceLocked()
            val st = previewSurfaceTexture
            previewSurfaceTexture = null
            if (st != null) {
                mainHandler.post { st.release() }
            }
        }
    }

    private fun openCameraLocked(st: SurfaceTexture) {
        if (device != null || opening) {
            // Already open; a new surface needs a fresh session.
            if (previewSurfaceTexture !== st) {
                releasePreviewSurfaceLocked()
                previewSurfaceTexture = st
                previewSurface = Surface(st)
                val dev = device
                if (dev != null) createSessionLocked() else if (!opening) {
                    // openCamera callback will create the session using the new surface.
                }
            }
            return
        }
        if (previewSurface == null || previewSurfaceTexture !== st) {
            releasePreviewSurfaceLocked()
            previewSurfaceTexture = st
            previewSurface = Surface(st)
        }
        if (characteristics == null) {
            val id = chooseCameraId()
            if (id == null) {
                running = false
                reportError("未找到可用摄像头")
                return
            }
            val chars = manager.getCameraCharacteristics(id)
            val caps = readCapabilities(id, chars)
            cameraId = id
            characteristics = chars
            capabilities = caps
            previewSize = caps.previewSize
            analysisSize = caps.analysisSize
            rotationDegrees = computeRotationDegrees(chars)
            mainHandler.post { onCapabilities(caps) }
        }
        val caps = capabilities ?: return
        st.setDefaultBufferSize(caps.previewSize.width, caps.previewSize.height)
        if (imageReader == null) createImageReaderLocked(caps)
        if (stillReader == null) createStillReaderLocked(caps)
        openCameraNowLocked()
    }

    private fun openCameraNowLocked() {
        val id = cameraId ?: return
        if (device != null || opening || !running || released) return
        try {
            opening = true
            manager.openCamera(id, stateCallback, handler)
        } catch (t: Throwable) {
            opening = false
            running = false
            Log.e(TAG, "CameraManager.openCamera failed", t)
            reportError("相机启动失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun createImageReaderLocked(caps: CameraCapabilities) {
        imageReader?.close()
        imageReader = ImageReader.newInstance(
            caps.analysisSize.width,
            caps.analysisSize.height,
            ImageFormat.YUV_420_888,
            3
        ).apply {
            setOnImageAvailableListener({ reader ->
                if (!running || released) {
                    reader.acquireLatestImage()?.close()
                    return@setOnImageAvailableListener
                }
                val now = System.currentTimeMillis()
                if (now - lastAnalyzeAt < ANALYSIS_INTERVAL_MS) {
                    reader.acquireLatestImage()?.close()
                    return@setOnImageAvailableListener
                }
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                lastAnalyzeAt = now
                try {
                    val bitmap = YuvFrameConverter.toUprightBitmap(image, rotationDegrees)
                    image.close()
                    analyzer.analyze(bitmap)
                } catch (t: Throwable) {
                    Log.w(TAG, "analysis conversion failed", t)
                    try {
                        image.close()
                    } catch (_: Throwable) {
                    }
                }
            }, handler)
        }
    }

    private fun createStillReaderLocked(caps: CameraCapabilities) {
        stillReader?.close()
        stillReader = ImageReader.newInstance(
            caps.photoSize.width,
            caps.photoSize.height,
            ImageFormat.JPEG,
            2
        ).apply {
            Log.d(TAG, "stillReader surface=${caps.photoSize.width}x${caps.photoSize.height}")
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                Log.d(TAG, "still image ${image.width}x${image.height} format=${image.format}")
                val captured = pendingCapture
                val failed = pendingCaptureError
                pendingCapture = null
                pendingCaptureError = null
                try {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    mainHandler.post { captured?.invoke(bytes) }
                } catch (t: Throwable) {
                    Log.w(TAG, "JPEG read failed", t)
                    mainHandler.post { failed?.invoke("读取照片失败") }
                } finally {
                    image.close()
                }
            }, handler)
        }
    }

    private fun createSessionLocked() {
        val dev = device ?: return
        val preview = previewSurface ?: return
        val reader = imageReader ?: return
        val still = stillReader ?: return
        if (!running || released) return
        session?.close()
        session = null
        try {
            @Suppress("DEPRECATION")
            dev.createCaptureSession(
                listOf(preview, reader.surface, still.surface),
                sessionCallback,
                handler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "createCaptureSession failed", t)
            reportError("无法创建相机预览会话")
        }
    }

    private fun teardownCameraLocked(quit: Boolean) {
        try {
            session?.close()
        } catch (_: Throwable) {
        }
        session = null
        try {
            device?.close()
        } catch (_: Throwable) {
        }
        device = null
        opening = false
        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null
        try {
            stillReader?.close()
        } catch (_: Throwable) {
        }
        stillReader = null
        pendingCapture = null
        pendingCaptureError = null
        // Keep the capability info so a resume can reuse it; free the surface.
        releasePreviewSurfaceLocked()
        previewSurfaceTexture = null
        if (quit) {
            characteristics = null
            capabilities = null
            cameraId = null
        }
    }

    private fun releasePreviewSurfaceLocked() {
        try {
            previewSurface?.release()
        } catch (_: Throwable) {
        }
        previewSurface = null
    }

    private fun applySettingsLocked() {
        val dev = device ?: return
        val capSession = session ?: return
        val preview = previewSurface ?: return
        val reader = imageReader ?: return
        val caps = capabilities ?: return
        val chars = characteristics ?: return
        try {
            val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(preview)
            builder.addTarget(reader.surface)
            populateRequest(builder, settings, caps, chars)
            capSession.setRepeatingRequest(builder.build(), null, handler)
        } catch (t: Throwable) {
            Log.e(TAG, "setRepeatingRequest failed", t)
            reportError("相机参数应用失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun populateRequest(
        builder: CaptureRequest.Builder,
        s: CameraSettings,
        caps: CameraCapabilities,
        chars: CameraCharacteristics
    ) {
        // Keep CONTROL_MODE_AUTO so that each 3A block can be individually
        // switched between automatic and manual.
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

        val manualExposure = s.proMode && s.manualExposure && caps.manualExposureAvailable
        if (manualExposure) {
            val isoRange = caps.isoRange!!
            val exposureRange = caps.exposureTimeRangeNs!!
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, s.iso.coerceIn(isoRange))
            builder.set(
                CaptureRequest.SENSOR_EXPOSURE_TIME,
                s.shutterNs.coerceIn(exposureRange)
            )
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            val evRange = caps.evRange
            if (evRange != null && caps.evStep > 0f) {
                // Leaving pro mode must restore true full-auto, not keep a
                // previously dialed EV/zoom/torch from the pro panel.
                val ev = if (s.proMode) s.ev else 0f
                val index = (ev / caps.evStep).roundToInt().coerceIn(evRange)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, index)
            }
        }

        val manualFocus = s.proMode && s.manualFocus && caps.manualFocusAvailable
        if (manualFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                s.focusDistance.coerceIn(0f, caps.minFocusDistance)
            )
        } else {
            val af = when {
                caps.afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ->
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                caps.afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) ->
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                caps.afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) ->
                    CaptureRequest.CONTROL_AF_MODE_AUTO
                else -> CaptureRequest.CONTROL_AF_MODE_OFF
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, af)
            if (af == CaptureRequest.CONTROL_AF_MODE_OFF) {
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
            }
        }

        val manualWb = s.proMode && s.manualWhiteBalance && caps.manualWhiteBalanceAvailable
        if (manualWb) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
            )
            val gains = CameraValueMath.kelvinToRgbGains(s.whiteBalanceKelvin, s.whiteBalanceTint)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_GAINS,
                RggbChannelVector(gains[0], gains[1], gains[1], gains[2])
            )
            builder.set(
                CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                ColorSpaceTransform(IDENTITY_TRANSFORM)
            )
        } else {
            val autoAwb = if (caps.awbModes.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO))
                CaptureRequest.CONTROL_AWB_MODE_AUTO
            else if (caps.awbModes.isNotEmpty()) caps.awbModes.first()
            else CaptureRequest.CONTROL_AWB_MODE_AUTO
            builder.set(CaptureRequest.CONTROL_AWB_MODE, autoAwb)
        }

        if (caps.zoomAvailable) {
            val zoom = if (s.proMode) s.zoom.coerceIn(caps.zoomMin, caps.zoomMax) else 1f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && caps.zoomRatioRange != null) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            } else {
                val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                if (active != null) {
                    val maxZ = caps.maxZoom.coerceAtLeast(1f)
                    val z = zoom.coerceIn(1f, maxZ)
                    val w = (active.width() / z).roundToInt().coerceAtLeast(1)
                    val h = (active.height() / z).roundToInt().coerceAtLeast(1)
                    val left = (active.centerX() - w / 2).coerceIn(active.left, active.right - w)
                    val top = (active.centerY() - h / 2).coerceIn(active.top, active.bottom - h)
                    builder.set(
                        CaptureRequest.SCALER_CROP_REGION,
                        Rect(left, top, left + w, top + h)
                    )
                }
            }
        }

        if (caps.torchSupported) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (s.proMode && s.torch) CaptureRequest.FLASH_MODE_TORCH
                else CaptureRequest.FLASH_MODE_OFF
            )
        }
    }

    private fun chooseCameraId(): String? {
        val ids = manager.cameraIdList
        return ids.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }

    private fun readCapabilities(id: String, chars: CameraCharacteristics): CameraCapabilities {
        val capsList = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.toSet() ?: emptySet()
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList()
        val analysisSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList()
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList()
        val previewSize = chooseSize(previewSizes, 4.0 / 3.0, 1280 * 960)
        val analysisSize = chooseSize(analysisSizes, 4.0 / 3.0, 640 * 480)
        // JPEG streams only accept camera-reported JPEG sizes; passing the
        // SurfaceTexture size (1280x960 here) is not guaranteed to be one.
        val photoSize = chooseSize(jpegSizes, 4.0 / 3.0, 1920 * 1440)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?.let { it.lower..it.upper }
        val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?.let { it.lower..it.upper }
        val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            ?.let { it.lower..it.upper }
        val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            ?.toFloat() ?: 0f
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val zoomRange: ClosedFloatingPointRange<Float>? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                    ?.let { it.lower..it.upper }
            } else null
        val hardwareLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED
        val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: -1
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList()
            ?: emptyList()
        val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList()
            ?: emptyList()
        return CameraCapabilities(
            cameraId = id,
            lensFacing = facing,
            sensorOrientation = sensorOrientation,
            hardwareLevel = hardwareLevel,
            manualSensorSupported = capsList.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
            ),
            manualPostProcessingSupported = capsList.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING
            ),
            rawSupported = capsList.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW
            ),
            isoRange = isoRange,
            exposureTimeRangeNs = exposureRange,
            evRange = evRange,
            evStep = evStep,
            minFocusDistance = minFocus,
            maxZoom = maxDigital,
            zoomRatioRange = zoomRange,
            previewSize = previewSize,
            analysisSize = analysisSize,
            photoSize = photoSize,
            torchSupported = flash,
            afModes = afModes,
            awbModes = awbModes
        )
    }

    private fun chooseSize(sizes: List<Size>?, targetAspect: Double, targetPixels: Int): Size {
        if (sizes.isNullOrEmpty()) {
            return if (targetAspect < 1.0) Size(960, 1280) else Size(1280, 960)
        }
        val sameAspect = sizes.filter {
            abs(it.width.toDouble() / it.height - targetAspect) < 0.02
        }
        val pool = sameAspect.ifEmpty { sizes }
        return pool.minByOrNull { abs(it.width.toLong() * it.height - targetPixels) }
            ?: sizes.first()
    }

    private fun computeRotationDegrees(chars: CameraCharacteristics): Int {
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
        // Front camera buffers are mirrored, but ML Kit should receive the
        // naturally rotated (unmirrored) image; sensor orientation still applies.
        val degrees = if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            sensor + displayRotationDegrees
        } else {
            sensor - displayRotationDegrees
        }
        return ((degrees % 360) + 360) % 360
    }

    private fun cameraErrorName(error: Int): String = when (error) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "相机被占用"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "相机数量超限"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "相机被系统禁用"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "相机设备错误"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "相机服务错误"
        else -> "未知($error)"
    }

    private fun reportError(message: String) {
        mainHandler.post { onError(message) }
    }
}
