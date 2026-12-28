package com.kphoto.coach.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameFeatureAnalyzerTest {

    private fun pixels(w: Int, h: Int, colorAt: (Int, Int) -> Int): IntArray {
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) out[y * w + x] = colorAt(x, y)
        return out
    }

    @Test
    fun blackFrameIsAvailableButNotUsable() {
        val f = FrameFeatureAnalyzer.analyze(pixels(64, 48) { _, _ -> 0xFF000000.toInt() }, 64, 48)
        assertTrue(f.available)
        assertTrue(f.clarity < 0.01f)
        assertEquals(0, f.dominantColors)
        assertEquals(0f, f.meanLuma, 0.01f)
        assertTrue(f.lines.isEmpty())
    }

    @Test
    fun redLeftGreenRightHasTwoColorsAndLowSymmetry() {
        val f = FrameFeatureAnalyzer.analyze(
            pixels(64, 48) { x, _ -> if (x < 32) 0xFFFF0000.toInt() else 0xFF00FF00.toInt() },
            64, 48
        )
        assertTrue(f.available)
        assertEquals(2, f.dominantColors)
        assertTrue("symmetry=${f.symmetry}", f.symmetry < 0.5f)
    }

    @Test
    fun texturedLeftHalfHasMoreVisualWeight() {
        val f = FrameFeatureAnalyzer.analyze(
            pixels(64, 48) { x, y ->
                if (x < 32 && ((x / 4 + y / 4) % 2 == 0)) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            },
            64, 48
        )
        assertTrue(f.available)
        assertTrue("leftWeight=${f.leftWeight}", f.leftWeight > 0.80f)
    }

    @Test
    fun horizonLineAndClarityAreDetected() {
        val f = FrameFeatureAnalyzer.analyze(
            pixels(96, 64) { _, y -> if (y < 32) 0xFFF0F0F0.toInt() else 0xFF101010.toInt() },
            96, 64
        )
        assertTrue(f.available)
        assertTrue("clarity=${f.clarity}", f.clarity > 0.1f)
        assertNotNull(f.horizonY)
        assertTrue("horizon=${f.horizonY}", f.horizonY!! in 0.42f..0.58f)
        assertTrue("lines=${f.lines.size}", f.lines.isNotEmpty())
    }
}
