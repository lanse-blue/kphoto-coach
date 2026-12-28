package com.kphoto.coach

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.kphoto.coach.camera.CameraCapabilities
import com.kphoto.coach.camera.CameraSettings
import com.kphoto.coach.core.CameraValueMath
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bottom-sheet style pro camera panel. Rows are created programmatically so
 * unsupported hardware controls can be disabled with an explicit note.
 */
class ProPanelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    companion object {
        const val KELVIN_MIN = 2500
        const val KELVIN_MAX = 8000
        const val SLIDER_STEPS = 1000
    }

    var onSettingsChanged: ((CameraSettings) -> Unit)? = null
    var onClose: (() -> Unit)? = null
    var onReset: (() -> Unit)? = null

    private var caps: CameraCapabilities? = null
    private var settings = CameraSettings()
    private var updatingUi = false

    private var proSwitch: Switch? = null
    private var manualExposureSwitch: Switch? = null
    private var manualFocusSwitch: Switch? = null
    private var manualWbSwitch: Switch? = null
    private var torchSwitch: Switch? = null

    private var isoSeek: SeekBar? = null
    private var isoValue: TextView? = null
    private var shutterSeek: SeekBar? = null
    private var shutterValue: TextView? = null
    private var evSeek: SeekBar? = null
    private var evValue: TextView? = null
    private var focusSeek: SeekBar? = null
    private var focusValue: TextView? = null
    private var kelvinSeek: SeekBar? = null
    private var kelvinValue: TextView? = null
    private var tintSeek: SeekBar? = null
    private var tintValue: TextView? = null
    private var zoomSeek: SeekBar? = null
    private var zoomValue: TextView? = null
    private var summary: TextView? = null

    private var exposureNote: TextView? = null
    private var isoRow: View? = null
    private var shutterRow: View? = null
    private var evRow: View? = null
    private var focusRow: View? = null
    private var kelvinRow: View? = null
    private var tintRow: View? = null
    private var zoomRow: View? = null

    private val mint = Color.parseColor("#71E6C0")
    private val white = Color.WHITE
    private val dim = Color.parseColor("#BCC2CB")
    private val surface = Color.parseColor("#23262D")
    private val muted = Color.parseColor("#969FAB")

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    init {
        orientation = VERTICAL
        background = rounded(Color.parseColor("#17191E"), 22f)
        isClickable = true
        setPadding(dp(14f), dp(8f), dp(14f), dp(18f))
    }

    /** Builds the rows once the camera capabilities (and hardware ranges) are known. */
    fun bind(newCaps: CameraCapabilities, initial: CameraSettings) {
        caps = newCaps
        settings = initial
        removeAllViews()
        resetReferences()

        addView(buildHeader())
        val mode = group()
        proSwitch = buildSwitch("启用专业模式", settings.proMode) { checked ->
            settings = settings.copy(proMode = checked)
            syncUi()
            emit()
        }
        mode.addView(proSwitch)
        summary = buildSmallText("").apply { setTextColor(mint) }
        mode.addView(summary)

        val exposure = group()
        manualExposureSwitch = buildSwitch("手动曝光", settings.manualExposure, newCaps.manualExposureAvailable) { checked ->
            settings = settings.copy(manualExposure = checked)
            syncUi()
            emit()
        }
        exposure.addView(manualExposureSwitch)

        val iso = buildSliderRow("感光度 ISO", SLIDER_STEPS)
        isoRow = iso.container
        isoSeek = iso.seek
        isoValue = iso.value
        exposure.addView(iso.container)
        iso.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingUi) return
                val range = caps?.isoRange ?: return
                val value = CameraValueMath.valueFromLogProgress(
                    progress, range.first.toFloat(), range.last.toFloat(), SLIDER_STEPS
                ).roundToInt().coerceIn(range)
                settings = settings.copy(iso = value)
                isoValue?.text = value.toString()
                emit()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val shutter = buildSliderRow("快门", SLIDER_STEPS)
        shutterRow = shutter.container
        shutterSeek = shutter.seek
        shutterValue = shutter.value
        exposure.addView(shutter.container)
        shutter.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingUi) return
                val range = caps?.exposureTimeRangeNs ?: return
                val value = CameraValueMath.valueFromLogProgress(
                    progress, range.first.toFloat(), range.last.toFloat(), SLIDER_STEPS
                ).toLong().coerceIn(range)
                settings = settings.copy(shutterNs = value)
                shutterValue?.text = CameraValueMath.formatShutter(value)
                emit()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val ev = buildSliderRow("曝光补偿 EV", 1)
        evRow = ev.container
        evSeek = ev.seek
        evValue = ev.value
        exposure.addView(ev.container)
        ev.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingUi) return
                val cap = caps ?: return
                val range = cap.evRange ?: return
                val index = range.first + progress
                val evValueNow = index * cap.evStep
                settings = settings.copy(ev = evValueNow)
                evValue?.text = CameraValueMath.formatEv(evValueNow)
                emit()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        exposureNote = buildSmallText("")
        exposure.addView(exposureNote)

        val focusGroup = group()
        manualFocusSwitch = buildSwitch("手动对焦", settings.manualFocus, newCaps.manualFocusAvailable) { checked ->
            settings = settings.copy(manualFocus = checked)
            syncUi()
            emit()
        }
        focusGroup.addView(manualFocusSwitch)

        val focus = buildSliderRow("对焦距离", SLIDER_STEPS)
        focusRow = focus.container
        focusSeek = focus.seek
        focusValue = focus.value
        focusGroup.addView(focus.container)
        focus.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingUi) return
                val minFocus = caps?.minFocusDistance ?: return
                val value = minFocus * progress / SLIDER_STEPS
                settings = settings.copy(focusDistance = value)
                focusValue?.text = CameraValueMath.formatFocus(value)
                emit()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val wb = group()
        manualWbSwitch = buildSwitch("手动白平衡", settings.manualWhiteBalance, newCaps.manualWhiteBalanceAvailable) { checked ->
            settings = settings.copy(manualWhiteBalance = checked)
            syncUi()
            emit()
        }
        wb.addView(manualWbSwitch)

        val kelvin = buildSliderRow("色温", KELVIN_MAX - KELVIN_MIN)
        kelvinRow = kelvin.container
        kelvinSeek = kelvin.seek
        kelvinValue = kelvin.value
        wb.addView(kelvin.container)
        kelvin.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingUi) return
                val kelvinNow = KELVIN_MIN + progress
                settings = settings.copy(whiteBalanceKelvin = kelvinNow)
                kelvinValue?.text = CameraValueMath.formatKelvin(kelvinNow)
                emit()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val tint = buildSliderRow("色调 · 绿至品红", 200)
        tintRow = tint.container
        tintSeek = tint.seek
        tintValue = tint.value
        wb.addView(tint.container)
        tint.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingUi) return
                val tintNow = (progress - 100) / 100f
                settings = settings.copy(whiteBalanceTint = tintNow)
                tintValue?.text = formatTint(tintNow)
                emit()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val lens = group()
        val zoom = buildSliderRow("变焦", SLIDER_STEPS)
        zoomRow = zoom.container
        zoomSeek = zoom.seek
        zoomValue = zoom.value
        lens.addView(zoom.container)
        zoom.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingUi) return
                val cap = caps ?: return
                val zoomNow = cap.zoomMin + (cap.zoomMax - cap.zoomMin) * progress / SLIDER_STEPS
                settings = settings.copy(zoom = zoomNow)
                zoomValue?.text = CameraValueMath.formatZoom(zoomNow)
                emit()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        torchSwitch = buildSwitch("持续补光", settings.torch, newCaps.torchSupported) { checked ->
            settings = settings.copy(torch = checked)
            emit()
        }
        lens.addView(torchSwitch)
        addView(buildCapabilityText(newCaps))

        syncUi()
    }

    private fun resetReferences() {
        proSwitch = null
        manualExposureSwitch = null
        manualFocusSwitch = null
        manualWbSwitch = null
        torchSwitch = null
        isoSeek = null; isoValue = null
        shutterSeek = null; shutterValue = null
        evSeek = null; evValue = null
        focusSeek = null; focusValue = null
        kelvinSeek = null; kelvinValue = null
        tintSeek = null; tintValue = null
        zoomSeek = null; zoomValue = null
        summary = null
        exposureNote = null
        isoRow = null; shutterRow = null; evRow = null; focusRow = null
        kelvinRow = null; tintRow = null; zoomRow = null
    }

    private fun emit() {
        summary?.text = buildSummary()
        onSettingsChanged?.invoke(settings)
    }

    private fun syncUi() {
        val cap = caps ?: return
        updatingUi = true
        try {
            val pro = settings.proMode
            proSwitch?.isChecked = pro
            manualExposureSwitch?.isEnabled = pro && cap.manualExposureAvailable
            manualFocusSwitch?.isEnabled = pro && cap.manualFocusAvailable
            manualWbSwitch?.isEnabled = pro && cap.manualWhiteBalanceAvailable
            torchSwitch?.isEnabled = pro && cap.torchSupported

            val manualExp = pro && settings.manualExposure && cap.manualExposureAvailable
            manualExposureSwitch?.isChecked = manualExp
            val isoActive = manualExp
            isoRow?.visibility = if (isoActive) VISIBLE else GONE
            shutterRow?.visibility = if (isoActive) VISIBLE else GONE
            isoSeek?.isEnabled = isoActive
            shutterSeek?.isEnabled = isoActive
            cap.isoRange?.let { range ->
                settings = settings.copy(
                    iso = settings.iso.coerceIn(range),
                    shutterNs = settings.shutterNs.coerceIn(
                        cap.exposureTimeRangeNs ?: 1_000_000L..1_000_000_000L
                    )
                )
                isoSeek?.max = SLIDER_STEPS
                isoSeek?.progress = CameraValueMath.logProgress(
                    settings.iso.toFloat(), range.first.toFloat(), range.last.toFloat(), SLIDER_STEPS
                )
                isoValue?.text = settings.iso.toString()
                cap.exposureTimeRangeNs?.let { exp ->
                    shutterSeek?.max = SLIDER_STEPS
                    shutterSeek?.progress = CameraValueMath.logProgress(
                        settings.shutterNs.toFloat(),
                        exp.first.toFloat(),
                        exp.last.toFloat(),
                        SLIDER_STEPS
                    )
                    shutterValue?.text = CameraValueMath.formatShutter(settings.shutterNs)
                }
            }

            val evRange = cap.evRange
            val evAvailable = evRange != null && evRange.last > evRange.first && cap.evStep > 0f
            val evActive = evAvailable && pro && !manualExp
            evRow?.visibility = if (evAvailable && !manualExp) VISIBLE else GONE
            exposureNote?.text = when {
                manualExp -> "手动曝光时，通过感光度和快门调节亮度。"
                !evAvailable -> "此镜头不支持曝光补偿。"
                cap.manualExposureAvailable -> "开启手动曝光可调节感光度和快门。"
                else -> "自动曝光时，可用 EV 调节亮度。"
            }
            evSeek?.isEnabled = evActive
            if (evRange != null && cap.evStep > 0f) {
                evSeek?.max = evRange.last - evRange.first
                val idx = if (pro) (settings.ev / cap.evStep).roundToInt().coerceIn(evRange) else 0
                evSeek?.progress = idx - evRange.first
                evValue?.text = CameraValueMath.formatEv(idx * cap.evStep)
            } else {
                evValue?.text = "—"
            }

            val manualF = pro && settings.manualFocus && cap.manualFocusAvailable
            manualFocusSwitch?.isChecked = manualF
            val focusActive = manualF && cap.manualFocusAvailable
            focusRow?.visibility = if (focusActive) VISIBLE else GONE
            focusSeek?.isEnabled = focusActive
            if (cap.manualFocusAvailable) {
                settings = settings.copy(focusDistance = settings.focusDistance.coerceIn(0f, cap.minFocusDistance))
                focusSeek?.max = SLIDER_STEPS
                focusSeek?.progress =
                    (settings.focusDistance / cap.minFocusDistance * SLIDER_STEPS).roundToInt()
                focusValue?.text = CameraValueMath.formatFocus(settings.focusDistance)
            } else {
                focusValue?.text = "—"
            }

            val manualW = pro && settings.manualWhiteBalance && cap.manualWhiteBalanceAvailable
            manualWbSwitch?.isChecked = manualW
            val wbActive = manualW && cap.manualWhiteBalanceAvailable
            kelvinRow?.visibility = if (wbActive) VISIBLE else GONE
            tintRow?.visibility = if (wbActive) VISIBLE else GONE
            kelvinSeek?.isEnabled = wbActive
            tintSeek?.isEnabled = wbActive
            settings = settings.copy(
                whiteBalanceKelvin = settings.whiteBalanceKelvin.coerceIn(KELVIN_MIN, KELVIN_MAX),
                whiteBalanceTint = settings.whiteBalanceTint.coerceIn(-1f, 1f)
            )
            kelvinSeek?.max = KELVIN_MAX - KELVIN_MIN
            kelvinSeek?.progress = settings.whiteBalanceKelvin - KELVIN_MIN
            kelvinValue?.text = CameraValueMath.formatKelvin(settings.whiteBalanceKelvin)
            tintSeek?.max = 200
            tintSeek?.progress = ((settings.whiteBalanceTint + 1f) * 100f).roundToInt()
            tintValue?.text = formatTint(settings.whiteBalanceTint)

            val zoomAvailable = cap.zoomAvailable
            zoomRow?.visibility = if (zoomAvailable) VISIBLE else GONE
            zoomSeek?.isEnabled = pro && zoomAvailable
            if (zoomAvailable) {
                settings = settings.copy(zoom = settings.zoom.coerceIn(cap.zoomMin, cap.zoomMax))
                zoomSeek?.max = SLIDER_STEPS
                val effectiveZoom = if (pro) settings.zoom else 1f
                zoomSeek?.progress =
                    ((effectiveZoom - cap.zoomMin) / (cap.zoomMax - cap.zoomMin) * SLIDER_STEPS)
                        .roundToInt().coerceIn(0, SLIDER_STEPS)
                zoomValue?.text = CameraValueMath.formatZoom(effectiveZoom)
            }
            torchSwitch?.isChecked = pro && cap.torchSupported && settings.torch

            summary?.text = buildSummary()
        } finally {
            updatingUi = false
        }
    }

    private fun buildSummary(): String {
        val cap = caps ?: return ""
        if (!settings.proMode) {
            return "当前为全自动，开启后可调节下方参数。"
        }
        val parts = mutableListOf<String>()
        parts += if (settings.manualExposure && cap.manualExposureAvailable) {
            "ISO ${settings.iso} · ${CameraValueMath.formatShutter(settings.shutterNs)}"
        } else {
            if (cap.evStep > 0f && cap.evRange?.let { it.last > it.first } == true)
                "EV ${CameraValueMath.formatEv(settings.ev)}" else "自动曝光"
        }
        parts += if (settings.manualFocus && cap.manualFocusAvailable) {
            "对焦 ${CameraValueMath.formatFocus(settings.focusDistance)}"
        } else "自动对焦"
        parts += if (settings.manualWhiteBalance && cap.manualWhiteBalanceAvailable) {
            "${settings.whiteBalanceKelvin}K"
        } else "自动白平衡"
        parts += CameraValueMath.formatZoom(settings.zoom)
        if (cap.torchSupported && settings.torch) parts += "补光"
        return parts.joinToString(" · ")
    }

    private fun buildHeader(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "专业调节"
            setTextColor(white)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        row.addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        fun action(label: String, primary: Boolean, click: () -> Unit) = TextView(context).apply {
            text = label
            setTextColor(if (primary) Color.parseColor("#10251F") else dim)
            textSize = 14f
            gravity = Gravity.CENTER
            minimumHeight = dp(44f)
            setPadding(dp(13f), 0, dp(13f), 0)
            background = RippleDrawable(ColorStateList.valueOf(0x33000000),
                rounded(if (primary) mint else surface, 22f), null)
            isFocusable = true
            setOnClickListener { click() }
        }
        row.addView(action("重置", false) { onReset?.invoke() })
        row.addView(action("收起", true) { onClose?.invoke() },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8f) })
        return row
    }

    private fun buildCapabilityText(cap: CameraCapabilities): TextView {
        val parts = mutableListOf<String>()
        parts += "镜头能力 · ${cap.hardwareLevelLabel}"
        parts += if (cap.rawSupported) "硬件支持 RAW" else "不支持 RAW"
        val line1 = parts.joinToString(" · ")
        val line2 = buildString {
            append("ISO ")
            append(cap.isoRange?.let { "${it.first}–${it.last}" } ?: "不支持")
            append(" · 快门 ")
            cap.exposureTimeRangeNs?.let { append("${CameraValueMath.formatShutter(it.first)}–${CameraValueMath.formatShutter(it.last)}") } ?: append("不支持")
            append(" · 对焦 ")
            append(if (cap.manualFocusAvailable) "${CameraValueMath.formatFocus(cap.minFocusDistance)}–∞" else "自动")
            append(" · 变焦 ")
            append(if (cap.zoomAvailable) "%.1fx–%.1fx".format(cap.zoomMin, cap.zoomMax) else "1.0x")
        }
        return buildSmallText("$line1\n$line2").apply {
            setTextColor(dim)
            setPadding(dp(6f), dp(12f), dp(6f), dp(6f))
        }
    }

    private fun buildSwitch(textValue: String, checked: Boolean, supported: Boolean = true, onChange: (Boolean) -> Unit): Switch {
        return Switch(context).apply {
            text = if (supported) textValue else "$textValue · 不支持"
            setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(white, muted)))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minimumHeight = dp(48f)
            switchPadding = dp(8f)
            isChecked = checked
            isSaveEnabled = false
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(mint, dim)
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor("#6671E6C0"), Color.parseColor("#33FFFFFF"))
            )
            setOnCheckedChangeListener { _, isChecked ->
                if (updatingUi) return@setOnCheckedChangeListener
                onChange(isChecked)
            }
            setPadding(0, dp(2f), 0, dp(2f))
        }
    }

    private data class SliderRow(
        val container: LinearLayout,
        val seek: SeekBar,
        val value: TextView
    )

    private fun buildSliderRow(label: String, max: Int): SliderRow {
        val container = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(2f), 0, 0)
        }
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val name = TextView(context).apply {
            text = label
            setTextColor(white)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val value = TextView(context).apply {
            text = "—"
            setTextColor(mint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
        }
        header.addView(name, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(value, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        container.addView(header)
        val seek = SeekBar(context).apply {
            this.max = max
            contentDescription = label
            minimumHeight = dp(44f)
            val tint = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(mint, muted))
            progressTintList = tint
            thumbTintList = tint
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#565D68"))
            isSaveEnabled = false
        }
        container.addView(seek, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return SliderRow(container, seek, value)
    }

    private fun group(): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = rounded(surface, 16f)
            setPadding(dp(14f), dp(4f), dp(14f), dp(6f))
        }
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8f)
        })
        return card
    }

    private fun buildSmallText(value: String): TextView {
        return TextView(context).apply {
            text = value
            setTextColor(dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(2f), 0, dp(2f))
        }
    }

    private fun formatTint(tint: Float): String {
        val v = (tint * 100f).roundToInt()
        return when {
            abs(v) <= 1 -> "0"
            v > 0 -> "品红 +$v"
            else -> "偏绿 $v"
        }
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()
}
