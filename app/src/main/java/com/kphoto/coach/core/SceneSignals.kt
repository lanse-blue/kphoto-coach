package com.kphoto.coach.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/** 构图辅助方式：既包含经典构图，也包含 k教摄影强调的"打破常规"构图。 */
enum class CompositionMethod(val label: String) {
    AUTO("自动"),
    THIRDS("三分"),
    CENTER("居中"),
    DIAGONAL("对角线"),
    LEADING("引导线"),
    FOREGROUND("前景"),
    SYMMETRY("对称"),
    FRAMING("框架"),
    TRIANGLE("三角形")
}

/** 姿态关键点（ML Kit Pose 的 15 个常用点）。 */
enum class BodyPoint {
    NOSE,
    LEFT_EYE,
    RIGHT_EYE,
    LEFT_SHOULDER,
    RIGHT_SHOULDER,
    LEFT_ELBOW,
    RIGHT_ELBOW,
    LEFT_WRIST,
    RIGHT_WRIST,
    LEFT_HIP,
    RIGHT_HIP,
    LEFT_KNEE,
    RIGHT_KNEE,
    LEFT_ANKLE,
    RIGHT_ANKLE
}

/** 归一化坐标点；inFrame 由 inFrameLikelihood 换算，低置信度点不参与构图判断。 */
data class PhotoPoint(
    val x: Float,
    val y: Float,
    val confidence: Float = 1f,
    val inFrame: Boolean = true
)

data class BodyGeometry(
    val points: Map<BodyPoint, PhotoPoint> = emptyMap()
) {
    fun get(point: BodyPoint): PhotoPoint? =
        points[point]?.takeIf { it.inFrame && it.confidence >= 0.5f }

    /** 取左右一对点的中点；若另一侧不可见，则退化使用可见的一侧。 */
    fun avg(first: BodyPoint, second: BodyPoint): PhotoPoint? {
        val a = get(first)
        val b = get(second)
        return when {
            a != null && b != null -> PhotoPoint(
                (a.x + b.x) / 2f,
                (a.y + b.y) / 2f,
                minOf(a.confidence, b.confidence),
                true
            )
            a != null -> a
            b != null -> b
            else -> null
        }
    }
}

/** 归一化的线（图像坐标系：x 向右、y 向下）。 */
data class PhotoLine(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val strength: Float = 1f
) {
    val angleDeg: Float
        get() = Math.toDegrees(atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())).toFloat()

    val length: Float
        get() = hypot(x2 - x1, y2 - y1)

    /** 线段是否穿过归一化矩形。用于"背景线条穿过头部 / 线条穿过主体"等规则。 */
    fun crosses(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ): Boolean {
        val dx = x2 - x1
        val dy = y2 - y1
        var tMin = 0f
        var tMax = 1f

        fun clipEdge(p: Float, d: Float, minV: Float, maxV: Float): Boolean {
            if (abs(d) < 1e-6f) return p in minV..maxV
            var t1 = (minV - p) / d
            var t2 = (maxV - p) / d
            if (t1 > t2) {
                val tmp = t1
                t1 = t2
                t2 = tmp
            }
            tMin = maxOf(tMin, t1)
            tMax = minOf(tMax, t2)
            return tMin <= tMax
        }

        return clipEdge(x1, dx, left, right) && clipEdge(y1, dy, top, bottom)
    }
}

/**
 * 在 160x120 下采样Bitmap上用纯 Kotlin 计算的传统图像特征。
 * available=false 表示这一帧没有可用的图像特征（例如分析器未完成或失败）。
 */
data class ImageFeatures(
    val available: Boolean = false,
    /** 0=非常模糊，1=清晰。 */
    val clarity: Float = 1f,
    /** 强边缘占比，越高背景越乱。 */
    val backgroundClutter: Float = 0f,
    /** 有存在感的主色数量。 */
    val dominantColors: Int = 0,
    /** 视觉重量在画面左半边的占比。 */
    val leftWeight: Float = 0.5f,
    /** 视觉重量在画面上半边的占比。 */
    val topWeight: Float = 0.5f,
    /** 0=不对称，1=左右高对称。 */
    val symmetry: Float = 0f,
    /** 地平线所在的归一化 y；null=没找到明确地平线。 */
    val horizonY: Float? = null,
    /** 检出的主要直线，最多 4 条，strength 0..1。 */
    val lines: List<PhotoLine> = emptyList(),
    /** 画面平均亮度 0..1。 */
    val meanLuma: Float = 0.5f
)

data class ChecklistItem(
    val label: String,
    val ok: Boolean
)

/**
 * 拍摄预设：顶部"模式"胶囊打开列表后可以选择。
 * 经典构图和场景模式都在这里，使规则落地后不需要再多层菜单。
 */
enum class CoachPreset(
    val label: String,
    val shootingMode: ShootingMode,
    val composition: CompositionMethod = CompositionMethod.AUTO,
    val oblique: Boolean = false
) {
    AUTO("自动推荐", ShootingMode.PORTRAIT, CompositionMethod.AUTO),
    PORTRAIT_THIRDS("人像·三分", ShootingMode.PORTRAIT, CompositionMethod.THIRDS),
    PORTRAIT_CENTER("人像·居中", ShootingMode.PORTRAIT, CompositionMethod.CENTER),
    PORTRAIT_DIAGONAL("人像·对角线", ShootingMode.PORTRAIT, CompositionMethod.DIAGONAL),
    PORTRAIT_LEADING("人像·引导线", ShootingMode.PORTRAIT, CompositionMethod.LEADING),
    PORTRAIT_FOREGROUND("人像·前景", ShootingMode.PORTRAIT, CompositionMethod.FOREGROUND),
    PORTRAIT_SYMMETRY("人像·对称", ShootingMode.PORTRAIT, CompositionMethod.SYMMETRY),
    PORTRAIT_FRAMING("人像·框架", ShootingMode.PORTRAIT, CompositionMethod.FRAMING),
    PORTRAIT_TRIANGLE("人像·三角形", ShootingMode.PORTRAIT, CompositionMethod.TRIANGLE),
    OBLIQUE("斜构图", ShootingMode.PORTRAIT, CompositionMethod.DIAGONAL, oblique = true),
    CHECKIN_LANDMARK("打卡·地标", ShootingMode.CHECKIN_LANDMARK, CompositionMethod.AUTO),
    CHECKIN_ATMOSPHERE("打卡·氛围", ShootingMode.CHECKIN_ATMOSPHERE, CompositionMethod.AUTO),
    LANDSCAPE("风光", ShootingMode.LANDSCAPE, CompositionMethod.AUTO),
    FOOD("美食", ShootingMode.FOOD, CompositionMethod.AUTO),
    ARCHITECTURE("建筑", ShootingMode.ARCHITECTURE, CompositionMethod.AUTO),
    NIGHT("夜景", ShootingMode.NIGHT, CompositionMethod.AUTO),
    STREET("街拍", ShootingMode.STREET, CompositionMethod.AUTO)
}
