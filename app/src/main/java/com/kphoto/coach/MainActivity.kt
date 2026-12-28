package com.kphoto.coach

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.kphoto.coach.camera.Camera2Controller
import com.kphoto.coach.camera.CameraCapabilities
import com.kphoto.coach.camera.CameraSettings
import com.kphoto.coach.core.GuidanceEngine
import com.kphoto.coach.core.CoachPreset
import com.kphoto.coach.core.SceneContext
import com.kphoto.coach.core.ShootingMode
import com.kphoto.coach.core.SideMode
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        private const val TAG = "KPhotoCoach"
    }

    private lateinit var textureView: TextureView
    private lateinit var overlay: CoachOverlayView
    private lateinit var permissionHint: TextView
    private lateinit var proButton: TextView
    private lateinit var proPanel: ScrollView
    private lateinit var proPanelView: ProPanelView
    private lateinit var presetPanel: ScrollView
    private lateinit var presetList: LinearLayout
    private lateinit var shutterButton: View
    private val presetRows = mutableMapOf<CoachPreset, View>()
    private var presetPanelOpen = false

    private val engine = GuidanceEngine()
    private lateinit var analyzer: CameraAnalyzer
    private lateinit var camera2: Camera2Controller
    private lateinit var sensorManager: SensorManager

    private var cameraSettings = CameraSettings()
    private var capabilities: CameraCapabilities? = null
    private var panelBound = false
    private var panelOpen = false
    private var capturing = false

    @Volatile private var lastRollDeg = 0f
    @Volatile private var lastPitchDeg = 0f
    private var pitchInitialized = false
    private var lastAspect = 4f / 3f

    private var fpsStart = 0L
    private var fpsCounter = 0
    private var fps = 0f
    private var cameraStarted = false

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                showHint(null)
                camera2.start()
            } else {
                showHint("需要相机权限才能实时分析构图\n请到系统设置中开启相机权限后返回")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(TAG, "onCreate")
        setContentView(R.layout.activity_main)

        textureView = findViewById(R.id.textureView)
        overlay = findViewById(R.id.overlay)
        permissionHint = findViewById(R.id.permissionHint)
        proButton = findViewById(R.id.proButton)
        proPanel = findViewById(R.id.proPanel)
        proPanelView = findViewById(R.id.proPanelView)
        presetPanel = findViewById(R.id.presetPanel)
        presetList = findViewById(R.id.presetList)
        shutterButton = findViewById(R.id.shutterButton)
        buildPresetPanel()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        analyzer = CameraAnalyzer { frame -> onAnalysisFrame(frame) }
        camera2 = Camera2Controller(
            context = this,
            analyzer = analyzer,
            onCapabilities = { caps ->
                runOnUiThread { onCameraCapabilities(caps) }
            },
            onError = { message ->
                runOnUiThread {
                    cameraStarted = false
                    showHint(message)
                }
            }
        )
        camera2.attach(textureView)

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (proPanel.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + dp(8f)
            (presetPanel.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + dp(8f)
            (proButton.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + dp(104f)
            (shutterButton.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + dp(168f)
            overlay.post { applyPreviewBounds() }
            insets
        }
        overlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            overlay.post { applyPreviewBounds() }
        }
        overlay.post { applyPreviewBounds() }

        overlay.onCycleSide = {
            val mode = engine.cycleSideMode()
            if (engine.shootingMode == ShootingMode.CHECKIN_ATMOSPHERE) {
                Toast.makeText(this, "氛围打卡：人物居中，不需要选边", Toast.LENGTH_SHORT).show()
            } else {
                val name = when (mode) {
                    SideMode.AUTO -> "自动选边"
                    SideMode.LEFT -> "人物在左"
                    SideMode.RIGHT -> "人物在右"
                }
                Toast.makeText(this, "人物位置：$name（再点画面切换）", Toast.LENGTH_SHORT).show()
            }
        }
        overlay.onModeToggle = {
            togglePresetPanel()
        }

        proButton.setOnClickListener {
            if (capabilities == null) {
                Toast.makeText(this, "相机准备中…", Toast.LENGTH_SHORT).show()
            } else {
                closePresetPanel()
                Log.d(TAG, "open pro panel")
                panelOpen = true
                proButton.visibility = View.GONE
                proPanel.visibility = View.VISIBLE
            }
        }
        proPanelView.onClose = {
            closeProPanel()
        }
        proPanelView.onReset = {
            val caps = capabilities
            if (caps != null) {
                cameraSettings = CameraSettings()
                proPanelView.bind(caps, cameraSettings)
                proPanel.scrollTo(0, 0)
                camera2.updateSettings(cameraSettings)
                updateProButton()
            }
        }
        proPanelView.onSettingsChanged = { updated ->
            Log.d(TAG, "settings changed: $updated")
            cameraSettings = updated
            camera2.updateSettings(updated)
            updateProButton()
        }
        shutterButton.setOnClickListener {
            if (capturing) return@setOnClickListener
            capturing = true
            camera2.takePhoto(
                onCaptured = { bytes ->
                    capturing = false
                    saveCapturedJpeg(bytes)
                },
                onError = { message ->
                    capturing = false
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
            )
        }

        if (hasCameraPermission()) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        Log.d(TAG, "onResume")
        if (hasCameraPermission()) {
            startCamera()
        }
    }

    override fun onPause() {
        Log.d(TAG, "onPause")
        capturing = false
        camera2.stop()
        cameraStarted = false
        super.onPause()
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        sensorManager.unregisterListener(this)
        camera2.release()
        analyzer.close()
        super.onDestroy()
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun startCamera() {
        if (cameraStarted) return
        cameraStarted = true
        showHint(null)
        camera2.start()
    }

    override fun onBackPressed() {
        when {
            presetPanelOpen -> closePresetPanel()
            panelOpen -> closeProPanel()
            else -> super.onBackPressed()
        }
    }

    private fun buildPresetPanel() {
        presetRows.clear()
        presetList.removeAllViews()
        for (p in CoachPreset.values()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                isFocusable = true
                setPadding(dp(20f), dp(11f), dp(20f), dp(10f))
                setOnClickListener {
                    engine.selectPreset(p)
                    overlay.clear()
                    closePresetPanel()
                    Toast.makeText(this@MainActivity, "拍摄配方：${p.label}", Toast.LENGTH_SHORT).show()
                }
            }
            val title = TextView(this).apply {
                text = p.label
                setTextColor(Color.WHITE)
                textSize = 15f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            }
            val sub = TextView(this).apply {
                text = presetSubtitle(p)
                setTextColor(Color.parseColor("#B9B9C2"))
                textSize = 11.5f
                setPadding(0, dp(2f), 0, 0)
            }
            row.addView(title)
            row.addView(sub)
            presetList.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            presetRows[p] = row
        }
    }

    private fun presetSubtitle(p: CoachPreset): String = when {
        p.oblique -> "对角线倾斜 20–45° · 打破水平"
        p.composition != com.kphoto.coach.core.CompositionMethod.AUTO -> "构图：${p.composition.label}"
        p.shootingMode == ShootingMode.CHECKIN_LANDMARK -> "地标放上一侧三分，人物在对侧下三分"
        p.shootingMode == ShootingMode.CHECKIN_ATMOSPHERE -> "环境占上半画面，人物居中在下"
        p == CoachPreset.AUTO -> "根据画面自动推荐构图"
        else -> "场景构图规则"
    }

    private fun togglePresetPanel() {
        if (presetPanelOpen) closePresetPanel() else openPresetPanel()
    }

    private fun openPresetPanel() {
        if (panelOpen) closeProPanel()
        presetPanelOpen = true
        for ((p, row) in presetRows) {
            row.setBackgroundColor(
                if (p == engine.preset) Color.argb(36, 246, 196, 83) else Color.TRANSPARENT
            )
        }
        proButton.visibility = View.GONE
        shutterButton.visibility = View.GONE
        proPanel.visibility = View.GONE
        presetPanel.scrollTo(0, 0)
        presetPanel.visibility = View.VISIBLE
    }

    private fun closePresetPanel() {
        if (!presetPanelOpen) return
        presetPanelOpen = false
        presetPanel.visibility = View.GONE
        proButton.visibility = View.VISIBLE
        shutterButton.visibility = View.VISIBLE
    }

    private fun closeProPanel() {
        if (!panelOpen) return
        Log.d(TAG, "close pro panel")
        panelOpen = false
        proPanel.scrollTo(0, 0)
        proPanel.visibility = View.GONE
        proButton.visibility = View.VISIBLE
    }

    private fun onCameraCapabilities(caps: CameraCapabilities) {
        Log.d(TAG, "capabilities: $caps")
        val previous = capabilities
        capabilities = caps
        val isoRange = caps.isoRange ?: 100..6400
        val expRange = caps.exposureTimeRangeNs ?: 1_000_000L..1_000_000_000L
        val evMin = caps.evRange?.first?.times(caps.evStep) ?: 0f
        val evMax = caps.evRange?.last?.times(caps.evStep) ?: 0f
        cameraSettings = cameraSettings.copy(
            iso = cameraSettings.iso.coerceIn(isoRange),
            shutterNs = cameraSettings.shutterNs.coerceIn(expRange),
            ev = cameraSettings.ev.coerceIn(minOf(evMin, evMax), maxOf(evMin, evMax)),
            focusDistance = cameraSettings.focusDistance.coerceIn(0f, caps.minFocusDistance),
            whiteBalanceKelvin = cameraSettings.whiteBalanceKelvin.coerceIn(
                ProPanelView.KELVIN_MIN, ProPanelView.KELVIN_MAX
            ),
            zoom = cameraSettings.zoom.coerceIn(caps.zoomMin, caps.zoomMax)
        )
        if (!panelBound || previous != caps) {
            proPanelView.bind(caps, cameraSettings)
            panelBound = true
        }
        camera2.updateSettings(cameraSettings)
        updateProButton()
    }

    private fun saveCapturedJpeg(bytes: ByteArray) {
        val name = "KPhotoCoach_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        var pendingUri: Uri? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/KPhotoCoach"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val uri = contentResolver.insert(collection, values)
                    ?: throw IllegalStateException("无法创建相册条目")
                pendingUri = uri
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("无法写入照片")
                val done = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, done, null, null)
                pendingUri = null
                Toast.makeText(this, "已保存到相册：Pictures/KPhotoCoach", Toast.LENGTH_SHORT).show()
            } else {
                val dir = File(
                    getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir,
                    "KPhotoCoach"
                )
                dir.mkdirs()
                val file = File(dir, name)
                file.writeBytes(bytes)
                Toast.makeText(this, "已保存：${file.absolutePath}", Toast.LENGTH_LONG).show()
            }
            Log.d(TAG, "photo saved: $name (${bytes.size} bytes)")
        } catch (t: Throwable) {
            pendingUri?.let {
                try {
                    contentResolver.delete(it, null, null)
                } catch (_: Throwable) {
                }
            }
            Log.e(TAG, "save photo failed", t)
            Toast.makeText(
                this,
                "保存失败：${t.message ?: t.javaClass.simpleName}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun updateProButton() {
        val s = cameraSettings
        if (!s.proMode) {
            proButton.text = "专业模式 · 自动"
        } else {
            val parts = mutableListOf("专业模式")
            parts += if (s.manualExposure && capabilities?.manualExposureAvailable == true) "手动曝光" else "自动曝光"
            if (s.manualFocus && capabilities?.manualFocusAvailable == true) parts += "手动对焦"
            if (s.manualWhiteBalance && capabilities?.manualWhiteBalanceAvailable == true) parts += "手动白平衡"
            proButton.text = parts.joinToString(" · ")
        }
    }

    private fun applyPreviewBounds() {
        if (!::overlay.isInitialized) return
        val content = overlay.previewContentRect(RectF())
        val areaW = content.width()
        val areaH = content.height()
        if (areaW <= 0f || areaH <= 0f) return
        val aspect = lastAspect.coerceIn(0.3f, 2.5f)
        val w: Float
        val h: Float
        if (areaW / areaH > aspect) {
            h = areaH
            w = h * aspect
        } else {
            w = areaW
            h = w / aspect
        }
        val left = content.left + (areaW - w) / 2f
        val top = content.top + (areaH - h) / 2f
        val lp = textureView.layoutParams as FrameLayout.LayoutParams
        val newW = w.roundToInt().coerceAtLeast(1)
        val newH = h.roundToInt().coerceAtLeast(1)
        val newLeft = left.roundToInt()
        val newTop = top.roundToInt()
        if (lp.width != newW || lp.height != newH || lp.leftMargin != newLeft || lp.topMargin != newTop) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.width = newW
            lp.height = newH
            lp.leftMargin = newLeft
            lp.topMargin = newTop
            textureView.layoutParams = lp
        }
    }

    private fun showHint(text: String?) {
        if (text == null) {
            permissionHint.visibility = TextView.GONE
        } else {
            permissionHint.text = text
            permissionHint.visibility = TextView.VISIBLE
        }
    }

    private fun onAnalysisFrame(frame: AnalysisFrame) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val now = System.currentTimeMillis()
            val ctx = SceneContext(
                rollDeg = lastRollDeg,
                brightness = frame.brightness,
                faceLuma = frame.faceLuma,
                labels = frame.labels,
                pitchDeg = lastPitchDeg,
                zoomRatio = if (cameraSettings.proMode) cameraSettings.zoom else 1f,
                body = frame.body,
                image = frame.features
            )
            val result = engine.update(frame.face, ctx, now)
            if (abs(lastAspect - frame.imageAspect) > 0.001f) {
                lastAspect = frame.imageAspect
                applyPreviewBounds()
            }

            if (fpsStart == 0L) fpsStart = now
            fpsCounter++
            val elapsed = now - fpsStart
            if (elapsed >= 1000L) {
                fps = fpsCounter * 1000f / elapsed
                fpsCounter = 0
                fpsStart = now
            }

            overlay.update(result, lastAspect, fps)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val gx = event.values[0]
        val gy = event.values[1]
        val gz = event.values[2]
        val horizontal = sqrt(gx * gx + gy * gy)
        if (horizontal > 0.5f) {
            lastRollDeg = Math.toDegrees(atan2(-gx.toDouble(), gy.toDouble())).toFloat()
            // Positive when the top of the phone leans away from the user:
            // the camera is tilted up looking at the subject (low angle).
            val pitch = Math.toDegrees(atan2(gz.toDouble(), horizontal.toDouble())).toFloat()
            if (!pitchInitialized) {
                lastPitchDeg = pitch
                pitchInitialized = true
            } else {
                lastPitchDeg += (pitch - lastPitchDeg) * 0.25f
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // no-op
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()
}
