package com.kphoto.coach.core

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure camera-value helpers used by the pro panel and by future distillation
 * rules. No Android imports so the math can be unit-tested on the JVM.
 */
object CameraValueMath {

    /** Formats a shutter speed given in nanoseconds, e.g. "1/250s" or "2s". */
    fun formatShutter(ns: Long): String {
        if (ns <= 0L) return "—"
        if (ns >= 1_000_000_000L) {
            val sec = ns / 1_000_000_000.0
            return if (abs(sec - sec.roundToInt()) < 0.02) "${sec.roundToInt()}s"
            else String.format(Locale.US, "%.1fs", sec)
        }
        val denom = 1_000_000_000.0 / ns
        val rounded = denom.roundToInt()
        return if (denom >= 1.0 && (rounded >= 10 || abs(denom - rounded) < 0.05)) "1/${rounded}s"
        else String.format(Locale.US, "%.2fs", ns / 1_000_000_000.0)
    }

    fun formatEv(ev: Float): String =
        if (abs(ev) < 0.05f) "0" else String.format(Locale.US, "%+.1f", ev.toDouble())

    fun formatFocus(diopters: Float): String {
        if (diopters <= 0.001f) return "∞"
        val meters = 1f / diopters
        return if (meters >= 1f) String.format(Locale.US, "%.1fm", meters)
        else String.format(Locale.US, "%.2fm", meters)
    }

    fun formatZoom(zoom: Float): String = String.format(Locale.US, "%.1fx", zoom)

    fun formatKelvin(kelvin: Int): String = "${kelvin}K"

    /** Maps a value to a 0..steps log slider position. */
    fun logProgress(value: Float, min: Float, max: Float, steps: Int): Int {
        if (steps <= 0 || min <= 0f || max <= min || value <= min) return 0
        val ratio = (ln(value / min) / ln(max / min)).coerceIn(0f, 1f)
        return (ratio * steps).roundToInt()
    }

    /** Inverse of [logProgress] with a geometric value scale. */
    fun valueFromLogProgress(progress: Int, min: Float, max: Float, steps: Int): Float {
        if (steps <= 0) return min
        val ratio = progress.toDouble().coerceIn(0.0, steps.toDouble()) / steps
        return (min * Math.pow((max / min).toDouble(), ratio)).toFloat()
    }

    /**
     * Approximate RGB gains to neutralise a blackbody illuminant of [kelvin]
     * (Tanner Helland approximation), with a green/magenta [tint] in -1..1
     * (positive = magenta). Higher Kelvin produces a warmer picture, which is
     * the usual camera-app convention for a manual white balance slider.
     *
     * Values are normalised to a green gain of 1 and clamped to a safe range.
     */
    fun kelvinToRgbGains(kelvin: Int, tint: Float): FloatArray {
        val t = kelvin.coerceIn(1500, 12000) / 100.0
        val r: Double = if (t <= 66) 255.0
        else 329.698727446 * Math.pow(t - 60.0, -0.1332047592)
        val g: Double = if (t <= 66) {
            99.4708025861 * ln(t) - 161.1195681661
        } else {
            288.1221695283 * Math.pow(t - 60.0, -0.0755148492)
        }
        val b: Double = when {
            t >= 66 -> 255.0
            t <= 19 -> 1.0
            else -> 138.5177312231 * ln(t - 10.0) - 305.0447927307
        }
        val rl = (r.coerceIn(1.0, 255.0) / 255.0).toFloat()
        val gl = (g.coerceIn(1.0, 255.0) / 255.0).toFloat()
        val bl = (b.coerceIn(1.0, 255.0) / 255.0).toFloat()
        val greenTint = 1f - 0.25f * tint.coerceIn(-1f, 1f)
        var gr = 1f / rl
        val gg = (1f / gl) * greenTint
        var gb = 1f / bl
        // Normalise so green is 1.
        gr /= gg
        gb /= gg
        return floatArrayOf(gr.coerceIn(0.25f, 4f), 1f, gb.coerceIn(0.25f, 4f))
    }
}
