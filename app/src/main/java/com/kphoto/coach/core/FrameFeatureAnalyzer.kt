package com.kphoto.coach.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 纯 Kotlin 的轻量图像特征分析（160x120 ARGB Bitmap，约 2~6ms）。
 * 目标不是"识别世界"，而是为构图教练提供可解释的线索：
 * 清晰度、背景杂乱度、主色数量、视觉重量分布、左右对称、地平线和主要直线。
 */
object FrameFeatureAnalyzer {
    private const val MIN_SIZE = 24

    fun analyze(pixels: IntArray, width: Int, height: Int): ImageFeatures {
        if (width < MIN_SIZE || height < MIN_SIZE || pixels.size < width * height) {
            return ImageFeatures()
        }
        val n = width * height
        val lum = FloatArray(n)
        val sat = FloatArray(n)
        var lumSum = 0f
        var visibleColors = 0
        val hueBins = IntArray(12)
        val coloredPixels = IntArray(12)
        var coloredTotal = 0

        for (i in 0 until n) {
            val c = pixels[i]
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            val l = 0.299f * r + 0.587f * g + 0.114f * b
            lum[i] = l
            lumSum += l
            val d = mx - mn
            val s = if (mx > 0.001f) d / mx else 0f
            sat[i] = s
            if (s > 0.22f && mx > 0.18f) {
                coloredTotal++
                val h = when (mx) {
                    r -> 60f * (((g - b) / max(d, 1e-4f)) % 6f)
                    g -> 60f * (((b - r) / max(d, 1e-4f)) + 2f)
                    else -> 60f * (((r - g) / max(d, 1e-4f)) + 4f)
                }.let { if (it < 0f) it + 360f else it }
                val bin = (h / 30f).toInt().coerceIn(0, 11)
                coloredPixels[bin]++
            }
        }
        val meanLuma = lumSum / n
        if (coloredTotal > n * 0.02f) {
            for (bin in 0..11) {
                if (coloredPixels[bin].toFloat() / coloredTotal >= 0.045f) visibleColors++
            }
        }

        // 清晰度：Laplacian 方差
        var lapSum = 0f
        var lapCount = 0
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val i = row + x
                val lap = 4f * lum[i] - lum[i - 1] - lum[i + 1] - lum[i - width] - lum[i + width]
                lapSum += lap * lap
                lapCount++
            }
        }
        val lapVariance = if (lapCount > 0) lapSum / lapCount else 0f
        val clarity = (lapVariance / 0.0022f).coerceIn(0f, 1f)

        // Sobel 梯度（背景杂乱度、视觉重量、地平线、Hough 都用）
        val mag = FloatArray(n)
        val gy = FloatArray(n)
        var edgeCount = 0
        var weightSum = 0f
        var leftW = 0f
        var topW = 0f
        var counter = 0
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val i = row + x
                val gxv = (lum[i - width + 1] + 2f * lum[i + 1] + lum[i + width + 1]) -
                    (lum[i - width - 1] + 2f * lum[i - 1] + lum[i + width - 1])
                val gyv = (lum[i + width - 1] + 2f * lum[i + width] + lum[i + width + 1]) -
                    (lum[i - width - 1] + 2f * lum[i - width] + lum[i - width + 1])
                val m = sqrt(gxv * gxv + gyv * gyv)
                mag[i] = m
                gy[i] = gyv
                if (m > 0.22f) edgeCount++
                val visibleWeight = if (m > 0.12f) {
                    val w = m * 0.6f + sat[i] * lum[i] * 0.5f
                    weightSum += w
                    if (x < width / 2) leftW += w
                    if (y < height / 2) topW += w
                    counter++
                    w
                } else 0f
                if (visibleWeight == 0f) Unit
            }
        }
        val innerCount = max(1, (width - 2) * (height - 2))
        val clutter = (edgeCount.toFloat() / innerCount).coerceIn(0f, 1f)
        val leftWeight = if (weightSum > 1e-4f) (leftW / weightSum).coerceIn(0f, 1f) else 0.5f
        val topWeight = if (weightSum > 1e-4f) (topW / weightSum).coerceIn(0f, 1f) else 0.5f

        // 左右对称：降采样为 16x12 的亮度块后比较镜像差异
        val gw = 16
        val gh = 12
        val grid = FloatArray(gw * gh)
        val gridCount = IntArray(gw * gh)
        for (y in 0 until height) {
            val gyi = (y * gh / height).coerceIn(0, gh - 1)
            for (x in 0 until width) {
                val gxi = (x * gw / width).coerceIn(0, gw - 1)
                val gi = gyi * gw + gxi
                grid[gi] += lum[y * width + x]
                gridCount[gi]++
            }
        }
        for (i in grid.indices) if (gridCount[i] > 0) grid[i] /= gridCount[i]
        var symDiff = 0f
        var symCount = 0
        for (y in 0 until gh) {
            for (x in 0 until gw / 2) {
                symDiff += abs(grid[y * gw + x] - grid[y * gw + (gw - 1 - x)])
                symCount++
            }
        }
        val symmetry = (1f - (symDiff / max(1, symCount)) / 0.13f).coerceIn(0f, 1f)

        // 地平线：最强的长水平边缘行（只取中部）
        val rowEnergy = FloatArray(height)
        for (y in 1 until height - 1) {
            var sum = 0f
            var cnt = 0
            for (x in 1 until width - 1) {
                sum += abs(gy[y * width + x])
                cnt++
            }
            rowEnergy[y] = if (cnt > 0) sum / cnt else 0f
        }
        var bestY = -1
        var bestEnergy = 0f
        var totalRowEnergy = 0f
        var rowCount = 0
        val midStart = (height * 0.18f).toInt().coerceAtLeast(1)
        val midEnd = (height * 0.82f).toInt().coerceAtMost(height - 2)
        for (y in midStart..midEnd) {
            val e = (rowEnergy[y - 1] + rowEnergy[y] + rowEnergy[y + 1]) / 3f
            totalRowEnergy += e
            rowCount++
            if (e > bestEnergy) {
                bestEnergy = e
                bestY = y
            }
        }
        val avgRowEnergy = if (rowCount > 0) totalRowEnergy / rowCount else 0f
        val horizonY = if (bestY > 0 && bestEnergy > avgRowEnergy * 1.7f && bestEnergy > 0.025f) {
            (bestY + 0.5f) / height
        } else null

        val lines = detectLines(mag, width, height)

        return ImageFeatures(
            available = true,
            clarity = clarity,
            backgroundClutter = clutter,
            dominantColors = visibleColors,
            leftWeight = leftWeight,
            topWeight = topWeight,
            symmetry = symmetry,
            horizonY = horizonY,
            lines = lines,
            meanLuma = meanLuma
        )
    }

    /** 轻量 Hough：36 个角度方向，最多返回 4 条经过非极大值抑制的长直线。 */
    private fun detectLines(mag: FloatArray, width: Int, height: Int): List<PhotoLine> {
        val cx = (width - 1) / 2f
        val cy = (height - 1) / 2f
        val maxPoints = 1400
        val xs = FloatArray(maxPoints)
        val ys = FloatArray(maxPoints)
        var count = 0
        val threshold = max(0.24f, percentileThreshold(mag, 0.90))
        for (y in 1 until height - 1 step 2) {
            for (x in 1 until width - 1 step 2) {
                val i = y * width + x
                if (mag[i] > threshold) {
                    xs[count] = x - cx
                    ys[count] = y - cy
                    count++
                    if (count >= maxPoints) break
                }
            }
            if (count >= maxPoints) break
        }
        if (count < 24) return emptyList()

        val thetaCount = 36
        val diagonal = hypot(width.toFloat(), height.toFloat())
        val rhoCount = (diagonal * 2f).toInt() + 1
        val rhoOffset = (diagonal.toFloat()).toInt()
        val cosT = FloatArray(thetaCount)
        val sinT = FloatArray(thetaCount)
        for (t in 0 until thetaCount) {
            val a = Math.toRadians(t * 5.0)
            cosT[t] = cos(a).toFloat()
            sinT[t] = sin(a).toFloat()
        }
        val acc = IntArray(thetaCount * rhoCount)
        for (p in 0 until count) {
            val px = xs[p]
            val py = ys[p]
            for (t in 0 until thetaCount) {
                val rho = px * cosT[t] + py * sinT[t]
                val ri = Math.round(rho).toInt() + rhoOffset
                if (ri in 0 until rhoCount) acc[t * rhoCount + ri]++
            }
        }
        val minVotes = max(10, (min(width, height) * 0.10f).toInt())
        val candidates = ArrayList<Int>()
        for (t in 0 until thetaCount) {
            for (ri in 0 until rhoCount) {
                if (acc[t * rhoCount + ri] >= minVotes) candidates.add(t * rhoCount + ri)
            }
        }
        candidates.sortByDescending { acc[it] }
        data class Candidate(val theta: Int, val rho: Int, val votes: Int)
        val picked = ArrayList<Candidate>()
        for (idx in candidates) {
            val t = idx / rhoCount
            val ri = idx % rhoCount
            val rho = (ri - rhoOffset).toFloat()
            var duplicate = false
            for (p in picked) {
                if (abs(p.theta - t) <= 2 && abs(p.rho - rho) < 8f) {
                    duplicate = true
                    break
                }
            }
            if (duplicate) continue
            picked.add(Candidate(t, ri, acc[idx]))
            if (picked.size >= 4) break
        }
        val result = ArrayList<PhotoLine>()
        for (c in picked) {
            val nx = cosT[c.theta]
            val ny = sinT[c.theta]
            val rho = (c.rho - rhoOffset).toFloat()
            val px = cx + rho * nx
            val py = cy + rho * ny
            val dx = -ny
            val dy = nx
            var tMin = -1e9f
            var tMax = 1e9f
            fun clip(p: Float, d: Float, maxV: Float) {
                if (abs(d) < 1e-6f) {
                    if (p < 0f || p > maxV) {
                        tMin = 1e9f
                        tMax = -1e9f
                    }
                } else {
                    val t1 = (0f - p) / d
                    val t2 = (maxV - p) / d
                    tMin = max(tMin, min(t1, t2))
                    tMax = min(tMax, max(t1, t2))
                }
            }
            clip(px, dx, width.toFloat())
            clip(py, dy, height.toFloat())
            if (tMin >= tMax) continue
            val x1 = (px + dx * tMin) / width
            val y1 = (py + dy * tMin) / height
            val x2 = (px + dx * tMax) / width
            val y2 = (py + dy * tMax) / height
            val len = hypot(x2 - x1, y2 - y1)
            if (len < 0.42f) continue
            val strength = (c.votes / (min(width, height) * 0.55f)).coerceIn(0f, 1f)
            result.add(PhotoLine(x1, y1, x2, y2, strength))
        }
        return result
    }

    private fun percentileThreshold(values: FloatArray, percentile: Double): Float {
        val sample = ArrayList<Float>(1024)
        val step = max(1, values.size / 1024)
        var i = 0
        while (i < values.size) {
            sample.add(values[i])
            i += step
        }
        if (sample.isEmpty()) return 0.24f
        sample.sort()
        return sample[((sample.size - 1) * percentile).toInt().coerceIn(0, sample.size - 1)]
    }
}
