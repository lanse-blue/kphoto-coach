package com.kphoto.coach

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.util.Log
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
    private var bound = false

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

    private val gold = Color.parseColor("#F6C453")
    private val white = Color.WHITE
    private val dim = Color.parseColor("#99FFFFFF")
    private val red = Color.parseColor("#FF6B6B")
    private val green = Color.parseColor("#35D07F")

    init {
        orientation = VERTICAL
        setBackgroundResource(R.drawable.bg_pro_panel)
        isClickable = true
        setPadding(dp(16f), dp(10f), dp(16f), dp(14f))
    }

    /** Builds the rows once the camera capabilities (and hardware ranges) are known. */
    fun bind(newCaps: CameraCapabilities, initial: CameraSettings) {
        caps = newCaps
        settings = initial
        bound = true
        removeAllViews()
        resetReferences()

        addView(buildHeader())
        addView(buildCapabilityText(newCaps))

        proSwitch = buildSwitch("专业模式（关闭时为全自动）", settings.proMode) { checked ->
            settings = settings.copy(proMode = checked)
            syncUi()
            emit()
        }
        addView(proSwitch)

        addView(sectionTitle("曝光"))
        manualExposureSwitch = buildSwitch("手动曝光（ISO + 快门）", settings.manualExposure) { checked ->
            settings = settings.copy(manualExposure = checked)
            syncUi()
            emit()
        }
        addView(manualExposureSwitch)

        val iso = buildSliderRow("ISO", SLIDER_STEPS)
        isoRow = iso.container
        isoSeek = iso.seek
        isoValue = iso.value
        addView(iso.container)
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
        addView(shutter.container)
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
        addView(ev.container)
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
        exposureNote = buildSmallText("EV 仅在自动曝光时生效；手动曝光请调节 ISO 与快门。")
        addView(exposureNote)

        addView(sectionTitle("对焦"))
        manualFocusSwitch = buildSwitch("手动对焦", settings.manualFocus) { checked ->
            settings = settings.copy(manualFocus = checked)
            syncUi()
            emit()
        }
        addView(manualFocusSwitch)

        val focus = buildSliderRow("对焦距离", SLIDER_STEPS)
        focusRow = focus.container
        focusSeek = focus.seek
        focusValue = focus.value
        addView(focus.container)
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

        addView(sectionTitle("白平衡"))
        manualWbSwitch = buildSwitch("手动白平衡", settings.manualWhiteBalance) { checked ->
            settings = settings.copy(manualWhiteBalance = checked)
            syncUi()
            emit()
        }
        addView(manualWbSwitch)

        val kelvin = buildSliderRow("色温", KELVIN_MAX - KELVIN_MIN)
        kelvinRow = kelvin.container
        kelvinSeek = kelvin.seek
        kelvinValue = kelvin.value
        addView(kelvin.container)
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

        val tint = buildSliderRow("色调（偏绿 ↔ 偏品红）", 200)
        tintRow = tint.container
        tintSeek = tint.seek
        tintValue = tint.value
        addView(tint.container)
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

        addView(sectionTitle("镜头"))
        val zoom = buildSliderRow("变焦", SLIDER_STEPS)
        zoomRow = zoom.container
        zoomSeek = zoom.seek
        zoomValue = zoom.value
        addView(zoom.container)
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

        torchSwitch = buildSwitch("手电筒（持续补光）", settings.torch) { checked ->
            settings = settings.copy(torch = checked)
            emit()
        }
        torchSwitch?.isEnabled = newCaps.torchSupported
        addView(torchSwitch)

        summary = buildSmallText("")
        summary?.setTextColor(gold)
        addView(summary)
        addView(buildSmallText("参数是否生效取决于设备相机 HAL；不支持的项已自动禁用。点击画面其他区域调整人物位置。"))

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
            torchSwitch?.isEnabled = cap.torchSupported

            val manualExp = pro && settings.manualExposure && cap.manualExposureAvailable
            manualExposureSwitch?.isChecked = manualExp
            val isoActive = manualExp
            isoRow?.alpha = if (isoActive) 1f else 0.4f
            shutterRow?.alpha = if (isoActive) 1f else 0.4f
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
            val evActive = evRange != null && evRange.last > evRange.first && (!pro || !manualExp)
            evRow?.alpha = if (evActive) 1f else 0.4f
            evSeek?.isEnabled = evActive
            if (evRange != null && cap.evStep > 0f) {
                evSeek?.max = evRange.last - evRange.first
                val idx = (settings.ev / cap.evStep).roundToInt().coerceIn(evRange)
                evSeek?.progress = idx - evRange.first
                evValue?.text = CameraValueMath.formatEv(idx * cap.evStep)
            } else {
                evValue?.text = "—"
            }

            val manualF = pro && settings.manualFocus && cap.manualFocusAvailable
            manualFocusSwitch?.isChecked = manualF
            val focusActive = manualF && cap.manualFocusAvailable
            focusRow?.isEnabled = focusActive
            focusRow?.alpha = if (focusActive) 1f else 0.4f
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
            kelvinRow?.alpha = if (wbActive) 1f else 0.4f
            tintRow?.alpha = if (wbActive) 1f else 0.4f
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
            if (zoomRow != null && zoomRow!!.visibility != if (zoomAvailable) View.VISIBLE else View.GONE) {
                zoomRow?.visibility = if (zoomAvailable) View.VISIBLE else View.GONE
            }
            if (zoomAvailable) {
                settings = settings.copy(zoom = settings.zoom.coerceIn(cap.zoomMin, cap.zoomMax))
                zoomSeek?.max = SLIDER_STEPS
                zoomSeek?.progress =
                    ((settings.zoom - cap.zoomMin) / (cap.zoomMax - cap.zoomMin) * SLIDER_STEPS)
                        .roundToInt().coerceIn(0, SLIDER_STEPS)
                zoomValue?.text = CameraValueMath.formatZoom(settings.zoom)
            }
            torchSwitch?.isChecked = settings.torch

            summary?.text = buildSummary()
        } finally {
            updatingUi = false
        }
    }

    private fun buildSummary(): String {
        val cap = caps ?: return ""
        if (!settings.proMode) {
            val evText = CameraValueMath.formatEv(settings.ev)
            return "当前：自动 · EV $evText · 变焦 ${CameraValueMath.formatZoom(settings.zoom)}" +
                if (settings.torch) " · 补光" else ""
        }
        val parts = mutableListOf<String>()
        parts += "专业"
        parts += if (settings.manualExposure && cap.manualExposureAvailable) {
            "ISO ${settings.iso} · ${CameraValueMath.formatShutter(settings.shutterNs)}"
        } else {
            "EV ${CameraValueMath.formatEv(settings.ev)}"
        }
        parts += if (settings.manualFocus && cap.manualFocusAvailable) {
            "MF ${CameraValueMath.formatFocus(settings.focusDistance)}"
        } else "AF"
        parts += if (settings.manualWhiteBalance && cap.manualWhiteBalanceAvailable) {
            "${settings.whiteBalanceKelvin}K"
        } else "AWB"
        parts += CameraValueMath.formatZoom(settings.zoom)
        if (settings.torch) parts += "补光"
        return "当前：" + parts.joinToString(" · ")
    }

    private fun buildHeader(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "专业模式"
            setTextColor(gold)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        row.addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val reset = TextView(context).apply {
            text = "重置"
            setTextColor(dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            isClickable = true
            setOnClickListener { onReset?.invoke() }
        }
        row.addView(reset)
        val close = TextView(context).apply {
            text = "收起"
            setTextColor(white)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14f), dp(6f), dp(4f), dp(6f))
            isClickable = true
            setOnClickListener {
                Log.d("KPhotoCoach", "panel close clicked")
                onClose?.invoke()
            }
        }
        row.addView(close)
        return row
    }

    private fun buildCapabilityText(cap: CameraCapabilities): TextView {
        val parts = mutableListOf<String>()
        parts += cap.hardwareLevelLabel
        parts += if (cap.manualExposureAvailable) "手动曝光 ✓" else "手动曝光 ✗"
        parts += if (cap.manualFocusAvailable) "手动对焦 ✓" else "手动对焦 ✗"
        parts += if (cap.manualWhiteBalanceAvailable) "手动白平衡 ✓" else "手动白平衡 ✗"
        parts += if (cap.rawSupported) "RAW ✓" else "RAW ✗"
        val line1 = parts.joinToString(" · ")
        val line2 = buildString {
            append("ISO ")
            append(cap.isoRange?.let { "${it.first}–${it.last}" } ?: "不支持")
            append(" · 快门 ")
            cap.exposureTimeRangeNs?.let { append("${CameraValueMath.formatShutter(it.first)}–${CameraValueMath.formatShutter(it.last)}") } ?: append("不支持")
            append(" · 对焦 ")
            append(if (cap.manualFocusAvailable) "0–${CameraValueMath.formatFocus(cap.minFocusDistance)}" else "不支持")
            append(" · 变焦 ")
            append(if (cap.zoomAvailable) "%.1fx–%.1fx".format(cap.zoomMin, cap.zoomMax) else "1.0x")
        }
        return buildSmallText("$line1\n$line2").apply {
            setTextColor(dim)
            setPadding(0, dp(2f), 0, dp(6f))
        }
    }

    private fun buildSwitch(textValue: String, checked: Boolean, onChange: (Boolean) -> Unit): Switch {
        return Switch(context).apply {
            text = textValue
            setTextColor(white)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isChecked = checked
            isSaveEnabled = false
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(gold, Color.parseColor("#B0FFFFFF"))
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor("#66F6C453"), Color.parseColor("#33FFFFFF"))
            )
            setOnCheckedChangeListener { _, isChecked ->
                if (updatingUi) return@setOnCheckedChangeListener
                Log.d("KPhotoCoach", "switch '$textValue' -> $isChecked")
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
            setTextColor(gold)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        header.addView(name, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(value, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        container.addView(header)
        val seek = SeekBar(context).apply {
            this.max = max
            progressTintList = ColorStateList.valueOf(gold)
            thumbTintList = ColorStateList.valueOf(gold)
            isSaveEnabled = false
        }
        container.addView(seek, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return SliderRow(container, seek, value)
    }

    private fun sectionTitle(title: String): TextView {
        return TextView(context).apply {
            text = title
            setTextColor(gold)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(0, dp(10f), 0, dp(2f))
        }
    }

    private fun buildSmallText(value: String): TextView {
        return TextView(context).apply {
            text = value
            setTextColor(dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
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
