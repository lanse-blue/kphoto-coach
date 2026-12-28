package com.kphoto.coach

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.graphics.Color
import com.kphoto.coach.core.GuidanceResult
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
import android.os.SystemClock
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
import androidx.activity.OnBackPressedCallback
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
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        private const val TAG = "KPhotoCoach"
        // An already captured JPEG may arrive after its Activity has been destroyed.
        private val photoWriter = Executors.newSingleThreadExecutor()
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
    private lateinit var scrim: View
    private lateinit var mode: TextView
    private lateinit var instruction: TextView
    private lateinit var advice: TextView
    private lateinit var scene: TextView
    private var current: GuidanceResult? = null
    private val mint = Color.parseColor("#71E6C0")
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
    private var resumed = false
    private val panelBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (presetPanelOpen) closePresetPanel() else closeProPanel()
        }
    }

    @Volatile private var lastRollDeg = 0f
    @Volatile private var lastPitchDeg = 0f
    private var pitchInitialized = false
    private var lastAspect = 3f / 4f

    private var fpsStart = 0L
    private var fpsCounter = 0
    private var fps = 0f
    private var cameraStarted = false

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                showHint(null)
                if (resumed) startCamera()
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
        scrim = findViewById(R.id.scrim)
        mode = findViewById(R.id.mode)
        scene = findViewById(R.id.scene)
        instruction = findViewById(R.id.instruction)
        // Reserve enough room for two lines without resizing the preview on every hint.
        instruction.setHeight(instruction.lineHeight * 2 + dp(4f))
        advice = findViewById(R.id.advice)
        mode.setOnClickListener { openSheet(false) }
        findViewById<View>(R.id.details).setOnClickListener { openSheet(true) }
        scrim.setOnClickListener { panelBack.handleOnBackPressed() }
        findViewById<android.widget.ImageButton>(R.id.grid).setOnClickListener {
            overlay.guidesVisible = !overlay.guidesVisible
            it.alpha = if (overlay.guidesVisible) 1f else 0.5f
            it.contentDescription = if (overlay.guidesVisible) "隐藏辅助线" else "显示辅助线"
        }
        onBackPressedDispatcher.addCallback(this, panelBack)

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

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { root, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        overlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            overlay.post { applyPreviewBounds() }
        }
        overlay.post { applyPreviewBounds() }

        overlay.setOnClickListener {
            if (engine.shootingMode == ShootingMode.CHECKIN_ATMOSPHERE) {
                Toast.makeText(this, "氛围打卡：人物居中，不需要选边", Toast.LENGTH_SHORT).show()
            } else {
                val name = when (engine.cycleSideMode()) {
                    SideMode.AUTO -> "自动选边"
                    SideMode.LEFT -> "人物在左"
                    SideMode.RIGHT -> "人物在右"
                }
                Toast.makeText(this, "人物位置：$name（再点画面切换）", Toast.LENGTH_SHORT).show()
            }
        }

        proButton.setOnClickListener {
            if (capabilities == null) {
                Toast.makeText(this, "相机准备中…", Toast.LENGTH_SHORT).show()
            } else {
                closePresetPanel()
                Log.d(TAG, "open pro panel")
                panelOpen = true
                panelBack.isEnabled = true
                showSheet(proPanel)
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
            if (capturing || !cameraStarted) return@setOnClickListener
            capturing = true
            shutterButton.alpha = 0.45f
            camera2.takePhoto(
                onCaptured = { bytes ->
                    photoWriter.execute { saveCapturedJpeg(bytes) }
                },
                onError = { message ->
                    finishCapture(message)
                }
            )
        }

        if (!hasCameraPermission()) {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        Log.d(TAG, "onResume")
        resumed = true
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        if (hasCameraPermission()) {
            startCamera()
        }
    }

    override fun onPause() {
        Log.d(TAG, "onPause")
        resumed = false
        sensorManager.unregisterListener(this)
        pitchInitialized = false
        current = null
        analyzer.invalidateSession()
        overlay.clear()
        engine.selectPreset(engine.preset)
        fpsStart = 0L
        fpsCounter = 0
        fps = 0f
        camera2.stop()
        cameraStarted = false
        super.onPause()
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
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

    private fun showSheet(view: ScrollView) {
        scrim.visibility = View.VISIBLE
        view.layoutParams = view.layoutParams.apply { height = (overlay.rootView.height * 0.60f).roundToInt() }
        view.visibility = View.VISIBLE
        view.scrollTo(0, 0)
    }

    private fun openSheet(details: Boolean) {
        val snapshot = current
        presetPanelOpen = true
        panelBack.isEnabled = true
        presetList.removeAllViews()
        fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(6f), dp(10f), dp(6f), dp(10f))
        }
        fun row() = LinearLayout(this).also {
            it.gravity = Gravity.CENTER_VERTICAL
            presetList.addView(it)
        }
        val muted = Color.parseColor("#BAC2CC")
        row().apply {
            addView(label(if (details) "构图详情" else "拍摄配方", 20f, Color.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("关闭", 15f, mint).apply {
                minHeight = dp(48f)
                gravity = Gravity.CENTER
                minWidth = dp(56f)
                setOnClickListener { closePresetPanel() }
            })
        }
        if (details) {
            presetList.addView(label(snapshot?.primary ?: "正在识别画面…", 17f, mint, true))
            if (snapshot != null) {
                presetList.addView(label(snapshot.secondary, 15f, Color.WHITE))
                for (chip in snapshot.statuses) row().apply {
                    val waiting = chip.detail in listOf("—", "未检测到", "-")
                    val color = if (waiting) muted else if (chip.ok) mint else Color.parseColor("#FFD28A")
                    addView(label(chip.label, 15f, muted), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(label(chip.detail, 15f, color, true))
                }
                presetList.addView(label(String.format(Locale.US, "当前画面快照   ·   分析 %.1f 帧/秒", fps), 13f, muted))
            }
        } else {
            val groups = listOf("推荐" to listOf(CoachPreset.AUTO),
                "人像构图" to CoachPreset.values().filter { it.shootingMode == ShootingMode.PORTRAIT && it != CoachPreset.AUTO },
                "场景与打卡" to CoachPreset.values().filter { it.shootingMode != ShootingMode.PORTRAIT })
            for ((name, presets) in groups) {
                if (presets.size > 1) presetList.addView(label(name, 14f, muted, true))
                val columns = if (presets.size == 1) 1 else if (resources.configuration.fontScale > 1.2f || resources.configuration.screenWidthDp < 350) 2 else 3
                for (items in presets.chunked(columns)) {
                    val line = row()
                    repeat(columns) { i ->
                        val p = items.getOrNull(i)
                        val selected = p == engine.preset
                        val button = if (p == null) View(this) else label(p.label.removePrefix("人像·"), 15f, if (selected) mint else Color.WHITE, selected).apply {
                            minHeight = dp(48f)
                            gravity = Gravity.CENTER
                            isSelected = selected
                            contentDescription = p.label
                            background = GradientDrawable().apply {
                                cornerRadius = dp(14f).toFloat()
                                setColor(if (selected) Color.parseColor("#193B34") else Color.parseColor("#272B32"))
                                if (selected) setStroke(dp(1f), mint)
                            }
                            setOnClickListener {
                                engine.selectPreset(p)
                                mode.text = p.label
                                current = null
                                overlay.clear()
                                closePresetPanel()
                            }
                        }
                        line.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply {
                            setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
                        })
                    }
                }
            }
        }
        showSheet(presetPanel)
    }

    private fun closePresetPanel() {
        if (!presetPanelOpen) return
        presetPanelOpen = false
        panelBack.isEnabled = false
        presetPanel.visibility = View.GONE
        scrim.visibility = View.GONE
    }

    private fun closeProPanel() {
        panelOpen = false
        panelBack.isEnabled = false
        proPanel.visibility = View.GONE
        scrim.visibility = View.GONE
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

    private fun finishCapture(message: String) = runOnUiThread {
        capturing = false
        if (!isDestroyed && !isFinishing) {
            shutterButton.alpha = 1f
            if (resumed) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun saveCapturedJpeg(bytes: ByteArray) {
        val name = "KPhotoCoach_" +
            SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".jpg"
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
                check(contentResolver.update(uri, done, null, null) > 0) { "无法发布照片到相册" }
                pendingUri = null
                finishCapture("已保存到相册：Pictures/KPhotoCoach")
            } else {
                val dir = File(
                    getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir,
                    "KPhotoCoach"
                )
                dir.mkdirs()
                val file = File(dir, name)
                check(file.createNewFile()) { "照片文件名重复" }
                try {
                    file.writeBytes(bytes)
                } catch (e: Exception) {
                    file.delete()
                    throw e
                }
                finishCapture("已保存：${file.absolutePath}")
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
            finishCapture("保存失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun updateProButton() {
        proButton.text = if (cameraSettings.proMode) "专业已开" else "专业设置"
        proButton.setTextColor(if (cameraSettings.proMode) mint else Color.WHITE)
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
            if (!cameraStarted || isFinishing || isDestroyed || frame.session != analyzer.session) return@runOnUiThread
            val now = SystemClock.elapsedRealtime()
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

            current = result
            val shortScene = result.sceneText.substringBefore("·").trim()
            if (scene.text != shortScene) scene.text = shortScene
            if (instruction.text != result.primary) instruction.text = result.primary
            if (advice.text != result.secondary) advice.text = result.secondary
            instruction.setTextColor(if (result.allGood) mint else Color.WHITE)
            overlay.update(result, lastAspect)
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
