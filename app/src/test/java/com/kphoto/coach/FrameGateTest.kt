package com.kphoto.coach

import org.junit.Assert.*
import org.junit.Test

class FrameGateTest {
    @Test fun pauseDiscardsOldResultsButDoesNotReuseBusyBuffer() {
        val gate = FrameGate()
        val first = gate.begin()
        assertNotNull(first)
        gate.invalidate()
        assertNotEquals(first, gate.session)
        assertTrue(gate.busy)
        assertNull(gate.begin())
        assertFalse(gate.finish())
        assertEquals(gate.session, gate.begin())
    }

    @Test fun shutdownWaitsForInFlightFrame() {
        val gate = FrameGate()
        gate.begin()
        assertFalse(gate.close())
        assertTrue(gate.finish())
        assertFalse(gate.close())
        assertNull(gate.begin())
    }

    @Test fun idleShutdownDisposesOnce() {
        val gate = FrameGate()
        assertTrue(gate.close())
        assertFalse(gate.close())
        assertTrue(gate.busy)
    }

    @Test fun faceSamplingUsesFullStrideAndRegionOrigin() {
        val pixels = IntArray(36)
        pixels[7] = 0xff0000
        pixels[9] = 0x00ff00
        pixels[19] = 0x0000ff
        pixels[21] = -1
        assertEquals(0.5f, sampleLuma(pixels, 6, 1, 1, 4, 4, 2), 0.00001f)
        assertEquals(0.299f, sampleLuma(pixels, 6, 1, 1, 2, 2, 4), 0.00001f)
    }
}
