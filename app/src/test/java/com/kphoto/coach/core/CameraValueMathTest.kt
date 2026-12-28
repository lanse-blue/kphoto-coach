package com.kphoto.coach.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraValueMathTest {

    @Test
    fun formatsShutterAsFractionOrSeconds() {
        assertEquals("—", CameraValueMath.formatShutter(0L))
        assertEquals("1/250s", CameraValueMath.formatShutter(4_000_000L))
        assertEquals("2s", CameraValueMath.formatShutter(2_000_000_000L))
        assertEquals("1.5s", CameraValueMath.formatShutter(1_500_000_000L))
    }

    @Test
    fun formatsFocusFromDioptersToMeters() {
        assertEquals("∞", CameraValueMath.formatFocus(0f))
        assertEquals("0.20m", CameraValueMath.formatFocus(5f))
        assertEquals("1.0m", CameraValueMath.formatFocus(1f))
    }

    @Test
    fun formatsEvAndZoom() {
        assertEquals("0", CameraValueMath.formatEv(0f))
        assertEquals("+0.5", CameraValueMath.formatEv(0.5f))
        assertEquals("-1.0", CameraValueMath.formatEv(-1f))
        assertEquals("2.0x", CameraValueMath.formatZoom(2f))
    }

    @Test
    fun logSliderRoundTripsEndpointsAndMidpoint() {
        val min = 50f
        val max = 3200f
        assertEquals(0, CameraValueMath.logProgress(min, min, max, 1000))
        assertEquals(1000, CameraValueMath.logProgress(max, min, max, 1000))
        val mid = CameraValueMath.valueFromLogProgress(500, min, max, 1000)
        assertEquals(min * kotlin.math.sqrt(max / min), mid, 0.5f)
        val progress = CameraValueMath.logProgress(mid, min, max, 1000)
        assertEquals(500, progress)
    }

    @Test
    fun lowerKelvinGivesCoolerPictureAndHigherKelvinWarmer() {
        // Camera-app convention: lower K boosts blue, higher K boosts red.
        val cool = CameraValueMath.kelvinToRgbGains(2500, 0f)
        val warm = CameraValueMath.kelvinToRgbGains(8000, 0f)
        assertEquals(1f, cool[1], 0.0001f)
        assertEquals(1f, warm[1], 0.0001f)
        assertTrue(cool[2] > cool[0])
        assertTrue(warm[0] >= warm[2])
    }

    @Test
    fun tintBoostsGreenWhenNegativeAndMagentaWhenPositive() {
        val neutral = CameraValueMath.kelvinToRgbGains(5500, 0f)
        val magenta = CameraValueMath.kelvinToRgbGains(5500, 0.8f)
        val green = CameraValueMath.kelvinToRgbGains(5500, -0.8f)
        assertTrue(magenta[0] > neutral[0] && magenta[2] > neutral[2])
        assertTrue(green[0] < neutral[0] || green[2] < neutral[2])
    }
}
