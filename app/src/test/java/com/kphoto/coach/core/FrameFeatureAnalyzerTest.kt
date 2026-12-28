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
    fun consecutiveEdgesAndSizeChangesDoNotLeakFrameState() {
        val horizontal = pixels(97, 65) { _, y -> if (y < 32) -1 else 0 }
        val vertical = pixels(97, 65) { x, _ -> if (x < 48) -1 else 0 }
        val first = FrameFeatureAnalyzer.analyze(horizontal, 97, 65)
        val firstLines = first.lines.toList()
        assertTrue(firstLines.isNotEmpty())
        assertEquals(31.5f / 65, first.horizonY!!, 0f)
        assertEquals(2f / 63, first.backgroundClutter, 0f)
        val second = FrameFeatureAnalyzer.analyze(vertical, 97, 65)
        assertTrue(second.lines.isNotEmpty())
        assertEquals(null, second.horizonY)
        assertEquals(firstLines, first.lines)
        assertEquals(first, FrameFeatureAnalyzer.analyze(horizontal, 97, 65))

        // 像素总数相同，但行宽和边界改变。
        FrameFeatureAnalyzer.analyze(horizontal, 65, 97)
        assertEquals(second, FrameFeatureAnalyzer.analyze(vertical, 97, 65))
    }

    @Test
    fun minimumFrameRetainsUnsaturatedClarity() {
        val frame = IntArray(24 * 24)
        frame[12 * 24 + 12] = 0xFF202020.toInt()
        val features = FrameFeatureAnalyzer.analyze(frame, 24, 24)
        val luma = 32f / 255f
        assertEquals(20f * luma * luma / (22 * 22) / 0.0022f, features.clarity, 1e-6f)
        assertTrue(features.lines.isEmpty())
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
