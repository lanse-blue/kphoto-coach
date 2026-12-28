package com.kphoto.coach

/** One owner at a time. Only the last owner (or idle close) disposes detectors. */
internal class FrameGate {
    @Volatile var session = 0L
        private set
    private var active = false
    private var closed = false
    val busy: Boolean @Synchronized get() = active || closed

    @Synchronized fun begin(): Long? {
        if (active || closed) return null
        active = true
        return session
    }

    @Synchronized fun invalidate() { session++ }

    @Synchronized fun finish(): Boolean {
        check(active)
        active = false
        return closed
    }

    @Synchronized fun close(): Boolean {
        if (closed) return false
        closed = true
        session++
        return !active
    }
}

/** Sample a non-empty rectangle directly in the full-frame ARGB buffer. */
internal fun sampleLuma(pixels: IntArray, stride: Int, left: Int, top: Int,
                        right: Int, bottom: Int, step: Int): Float {
    var sum = 0.0
    var count = 0
    for (y in top until bottom step step) {
        for (x in left until right step step) {
            val p = pixels[y * stride + x]
            sum += (0.299 * (p shr 16 and 255) + 0.587 * (p shr 8 and 255) + 0.114 * (p and 255)) / 255.0
            count++
        }
    }
    return (sum / count).toFloat()
}
