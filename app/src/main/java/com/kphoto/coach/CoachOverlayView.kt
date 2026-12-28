package com.kphoto.coach

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import com.kphoto.coach.core.BodyPoint
import com.kphoto.coach.core.CoachPreset
import com.kphoto.coach.core.GuidanceResult
import com.kphoto.coach.core.PhotoLine
import com.kphoto.coach.core.ShootingMode
import com.kphoto.coach.core.Side
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure Canvas HUD drawn over the Camera2 TextureView:
 *  - rule-of-thirds grid and the target head position (gold ring / green when ready)
 *  - tracked face box and a movement arrow
 *  - spirit level bubble
 *  - top guidance card (primary instruction + secondary hint + scene pill)
 *  - tap the mode pill to open the 17-preset picker (composition + scene recipes);
 *    tap elsewhere to cycle AUTO / LEFT / RIGHT
 *  - bottom status chips (portrait: 位置 / 距离 / 留白 / 水平 / 视线)
 */
class CoachOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        const val TOP_BAR_DP = 148f
        const val BOTTOM_BAR_DP = 132f
    }

    private val gold = Color.parseColor("#F6C453")
    private val green = Color.parseColor("#35D07F")
    private val red = Color.parseColor("#FF6B6B")
    private val cyan = Color.parseColor("#5AD8F5")
    private val cardColor = Color.parseColor("#E61A1A1E")
    private val white = Color.WHITE

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    private val typeNormal = Typeface.create("sans-serif", Typeface.NORMAL)
    private val typeBold = Typeface.create("sans-serif", Typeface.BOLD)
    private val typeMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val tmpContent = RectF()
    private val tmpPreview = RectF()

    private var result: GuidanceResult? = null
    private var previewAspect = 4f / 3f
    private var fps = 0f
    private var insetTop = 0
    private var insetBottom = 0

    /** Invoked when the top mode pill is tapped. */
    var onModeToggle: (() -> Unit)? = null
    /** Invoked when the preview/HUD is tapped outside the mode pill. */
    var onCycleSide: (() -> Unit)? = null

    private val modePillRect = RectF()
    private var downX = 0f
    private var downY = 0f

    init {
        isClickable = true
        setOnApplyWindowInsetsListener { _, insets: WindowInsets ->
            insetTop = insets.systemWindowInsetTop
            insetBottom = insets.systemWindowInsetBottom
            invalidate()
            insets
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestApplyInsets()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                val slop = dp(12f)
                if (abs(event.x - downX) <= slop && abs(event.y - downY) <= slop) {
                    if (modePillRect.contains(event.x, event.y)) {
                        onModeToggle?.invoke()
                    } else {
                        onCycleSide?.invoke()
                    }
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> return true
            else -> return super.onTouchEvent(event)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    fun update(result: GuidanceResult?, previewAspect: Float, fps: Float = 0f) {
        this.result = result
        this.previewAspect = previewAspect
        this.fps = fps
        invalidate()
    }

    fun clear() {
        result = null
        fps = 0f
        invalidate()
    }

    /** Area between the top card and the bottom chips where the camera preview lives. */
    fun previewContentRect(out: RectF = RectF()): RectF {
        val top = insetTop + dp(TOP_BAR_DP)
        val bottom = height - insetBottom - dp(BOTTOM_BAR_DP)
        out.set(0f, top.toFloat(), width.toFloat(), max(top + 1, bottom).toFloat())
        return out
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        val content = previewContentRect(tmpContent)
        val pr = fitCenter(previewAspect.coerceIn(0.3f, 2.5f), content, tmpPreview)

        stroke.pathEffect = null
        stroke.strokeWidth = dp(1f)
        stroke.color = Color.argb(40, 255, 255, 255)
        canvas.drawRect(pr, stroke)

        val res = result
        if (res == null) {
            drawText(canvas, "正在识别画面…", content.centerX(), content.centerY(), 16f, white, false, Paint.Align.CENTER)
            drawTopCard(canvas, null)
            drawBottomChips(canvas, null)
            return
        }

        drawThirds(canvas, pr)
        drawGuides(canvas, pr, res)
        drawBody(canvas, pr, res)
        drawLandmarkGuide(canvas, pr, res)
        drawExtraTargets(canvas, pr, res)
        drawLevel(canvas, pr, res)
        if (res.face != null) drawFaceAndTarget(canvas, pr, res)
        drawTopCard(canvas, res)
        drawBottomChips(canvas, res)

        if (fps > 0f) {
            drawText(
                canvas,
                String.format(Locale.US, "%.1f fps", fps),
                pr.right - dp(8f),
                pr.bottom - dp(8f),
                10f,
                Color.argb(150, 255, 255, 255),
                false,
                Paint.Align.RIGHT
            )
        }
    }

    private fun drawThirds(canvas: Canvas, pr: RectF) {
        stroke.strokeWidth = dp(1f)
        stroke.color = Color.argb(64, 255, 255, 255)
        stroke.pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(5f)), 0f)
        val x1 = pr.left + pr.width() / 3f
        val x2 = pr.left + pr.width() * 2f / 3f
        val y1 = pr.top + pr.height() / 3f
        val y2 = pr.top + pr.height() * 2f / 3f
        canvas.drawLine(x1, pr.top, x1, pr.bottom, stroke)
        canvas.drawLine(x2, pr.top, x2, pr.bottom, stroke)
        canvas.drawLine(pr.left, y1, pr.right, y1, stroke)
        canvas.drawLine(pr.left, y2, pr.right, y2, stroke)
        stroke.pathEffect = null
    }

    /** Composition / leading-line guides computed by GuidanceEngine. */
    private fun drawGuides(canvas: Canvas, pr: RectF, res: GuidanceResult) {
        if (res.guideSegments.isEmpty()) return
        stroke.pathEffect = null
        stroke.strokeWidth = dp(2.2f)
        stroke.color = Color.argb(225, Color.red(cyan), Color.green(cyan), Color.blue(cyan))
        for (line: PhotoLine in res.guideSegments) {
            val x1 = pr.left + line.x1 * pr.width()
            val y1 = pr.top + line.y1 * pr.height()
            val x2 = pr.left + line.x2 * pr.width()
            val y2 = pr.top + line.y2 * pr.height()
            canvas.drawLine(x1, y1, x2, y2, stroke)
            fill.color = cyan
            canvas.drawCircle(x1, y1, dp(4.5f), fill)
            canvas.drawCircle(x2, y2, dp(4.5f), fill)
        }
    }

    /** Body landmarks and skeleton, kept subtle so they do not fight the face box. */
    private fun drawBody(canvas: Canvas, pr: RectF, res: GuidanceResult) {
        val body = res.body ?: return
        val pairs = listOf(
            BodyPoint.LEFT_EYE to BodyPoint.RIGHT_EYE,
            BodyPoint.LEFT_SHOULDER to BodyPoint.RIGHT_SHOULDER,
            BodyPoint.LEFT_SHOULDER to BodyPoint.LEFT_ELBOW,
            BodyPoint.LEFT_ELBOW to BodyPoint.LEFT_WRIST,
            BodyPoint.RIGHT_SHOULDER to BodyPoint.RIGHT_ELBOW,
            BodyPoint.RIGHT_ELBOW to BodyPoint.RIGHT_WRIST,
            BodyPoint.LEFT_SHOULDER to BodyPoint.LEFT_HIP,
            BodyPoint.RIGHT_SHOULDER to BodyPoint.RIGHT_HIP,
            BodyPoint.LEFT_HIP to BodyPoint.RIGHT_HIP,
            BodyPoint.LEFT_HIP to BodyPoint.LEFT_KNEE,
            BodyPoint.LEFT_KNEE to BodyPoint.LEFT_ANKLE,
            BodyPoint.RIGHT_HIP to BodyPoint.RIGHT_KNEE,
            BodyPoint.RIGHT_KNEE to BodyPoint.RIGHT_ANKLE
        )
        stroke.pathEffect = null
        stroke.strokeWidth = dp(1.4f)
        stroke.color = Color.argb(140, Color.red(cyan), Color.green(cyan), Color.blue(cyan))
        for ((a, b) in pairs) {
            val p1 = body.get(a) ?: continue
            val p2 = body.get(b) ?: continue
            canvas.drawLine(
                pr.left + p1.x * pr.width(), pr.top + p1.y * pr.height(),
                pr.left + p2.x * pr.width(), pr.top + p2.y * pr.height(), stroke
            )
        }
        fill.color = Color.argb(210, Color.red(cyan), Color.green(cyan), Color.blue(cyan))
        for (p in body.points.values) {
            if (!p.inFrame || p.confidence < 0.5f) continue
            canvas.drawCircle(
                pr.left + p.x * pr.width(),
                pr.top + p.y * pr.height(),
                dp(2.7f),
                fill
            )
        }
    }

    /** Four-thirds target points / additional targets from the engine. */
    private fun drawExtraTargets(canvas: Canvas, pr: RectF, res: GuidanceResult) {
        if (res.extraTargets.isEmpty()) return
        stroke.pathEffect = null
        stroke.strokeWidth = dp(1.5f)
        stroke.color = Color.argb(190, Color.red(cyan), Color.green(cyan), Color.blue(cyan))
        for (t in res.extraTargets) {
            val x = pr.left + t.x * pr.width()
            val y = pr.top + t.y * pr.height()
            canvas.drawCircle(x, y, dp(7f), stroke)
            fill.color = cyan
            canvas.drawCircle(x, y, dp(2f), fill)
        }
    }

    /**
     * In 打卡·地标 mode the landmark is assumed to sit on the opposite upper
     * third. This marker is a composition guide, not a landmark detector.
     */
    private fun drawLandmarkGuide(canvas: Canvas, pr: RectF, res: GuidanceResult) {
        if (res.shootingMode != ShootingMode.CHECKIN_LANDMARK) return
        val third = 1f / 3f
        val landmarkXThird = if (res.targetSide == Side.LEFT) 2f * third else third
        val lx = pr.left + landmarkXThird * pr.width()
        val ly = pr.top + third * pr.height()

        fill.color = Color.argb(32, Color.red(gold), Color.green(gold), Color.blue(gold))
        canvas.drawCircle(lx, ly, dp(28f), fill)
        stroke.pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f)
        stroke.strokeWidth = dp(1.5f)
        stroke.color = Color.argb(210, Color.red(gold), Color.green(gold), Color.blue(gold))
        canvas.drawCircle(lx, ly, dp(28f), stroke)
        stroke.pathEffect = null
        drawText(canvas, "地标", lx, ly + dp(4f), 10.5f, gold, true, Paint.Align.CENTER)
    }

    private fun drawLevel(canvas: Canvas, pr: RectF, res: GuidanceResult) {
        val cx = pr.centerX()
        val cy = pr.top + dp(26f)
        val half = dp(54f)
        val halfH = dp(15f)
        fill.color = Color.argb(150, 14, 14, 16)
        canvas.drawRoundRect(cx - half, cy - halfH, cx + half, cy + halfH, halfH, halfH, fill)

        stroke.pathEffect = null
        stroke.strokeWidth = dp(1.5f)
        stroke.color = Color.argb(190, 255, 255, 255)
        canvas.drawLine(cx - dp(34f), cy, cx + dp(34f), cy, stroke)
        canvas.drawLine(cx - dp(34f), cy - dp(4f), cx - dp(34f), cy + dp(4f), stroke)
        canvas.drawLine(cx + dp(34f), cy - dp(4f), cx + dp(34f), cy + dp(4f), stroke)
        stroke.color = Color.argb(110, 255, 255, 255)
        canvas.drawLine(cx, cy - dp(6f), cx, cy + dp(6f), stroke)

        // Bubble moves toward the raised side, like a real spirit level.
        val offset = -(res.rollDeg / 15f).coerceIn(-1f, 1f) * dp(34f)
        fill.color = if (res.levelOk) green else red
        canvas.drawCircle(cx + offset, cy, dp(5f), fill)
    }

    private fun drawFaceAndTarget(canvas: Canvas, pr: RectF, res: GuidanceResult) {
        val face = res.face ?: return
        val ringColor = if (res.allGood) green else gold

        val tx = pr.left + res.targetX * pr.width()
        val ty = pr.top + res.targetY * pr.height()

        fill.color = Color.argb(30, Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor))
        canvas.drawCircle(tx, ty, dp(30f), fill)
        stroke.pathEffect = null
        stroke.strokeWidth = dp(2f)
        stroke.color = ringColor
        canvas.drawCircle(tx, ty, dp(30f), stroke)
        fill.color = ringColor
        canvas.drawCircle(tx, ty, dp(3.5f), fill)

        val fx = pr.left + face.cx * pr.width()
        val fy = pr.top + face.cy * pr.height()
        val fw = face.w * pr.width()
        val fh = face.h * pr.height()
        val left = fx - fw / 2f
        val top = fy - fh / 2f
        val right = fx + fw / 2f
        val bottom = fy + fh / 2f

        val boxColor = if (res.allGood) green else gold
        stroke.color = boxColor
        stroke.strokeWidth = dp(2f)
        canvas.drawRoundRect(left, top, right, bottom, dp(10f), dp(10f), stroke)

        // Movement arrow from the face toward the target head position.
        val dx = tx - fx
        val dy = ty - fy
        val dist = sqrt(dx * dx + dy * dy)
        if (!res.allGood && dist > dp(46f)) {
            val startOffset = (min(fw, fh) * 0.5f + dp(10f)).coerceIn(dp(22f), dp(70f))
            drawArrow(canvas, fx, fy, tx, ty, ringColor, startOffset)
        }
    }

    private fun drawArrow(
        canvas: Canvas,
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        color: Int,
        startOffset: Float
    ) {
        val dx = toX - fromX
        val dy = toY - fromY
        val len = sqrt(dx * dx + dy * dy)
        val endOffset = dp(36f)
        if (len <= startOffset + endOffset + dp(4f)) return
        val ux = dx / len
        val uy = dy / len
        val sx = fromX + ux * startOffset
        val sy = fromY + uy * startOffset
        val ex = toX - ux * endOffset
        val ey = toY - uy * endOffset

        stroke.color = color
        stroke.strokeWidth = dp(2.5f)
        stroke.pathEffect = null
        canvas.drawLine(sx, sy, ex, ey, stroke)

        val head = dp(9f)
        val half = dp(5.5f)
        val px = -uy
        val py = ux
        path.reset()
        path.moveTo(ex, ey)
        path.lineTo(ex - ux * head + px * half, ey - uy * head + py * half)
        path.lineTo(ex - ux * head - px * half, ey - uy * head - py * half)
        path.close()
        fill.color = color
        canvas.drawPath(path, fill)
    }

    private fun drawTopCard(canvas: Canvas, res: GuidanceResult?) {
        val left = dp(16f)
        val right = width - dp(16f)
        val top = insetTop + dp(10f)
        val bottom = top + dp(124f)
        val radius = dp(20f)

        fill.color = cardColor
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, fill)

        // Accent bar
        fill.color = if (res != null && res.allGood) green else gold
        canvas.drawRoundRect(left, top + dp(20f), left + dp(4f), bottom - dp(20f), dp(2f), dp(2f), fill)

        val contentLeft = left + dp(18f)
        val contentRight = right - dp(14f)

        // Header row: brand + mode pill + scene pill
        drawText(canvas, "构图教练", contentLeft, top + dp(25f), 12f, gold, true, Paint.Align.LEFT)

        val modeText = when {
            res == null -> "自动推荐"
            res.preset != CoachPreset.AUTO -> res.preset.label
            else -> modeLabel(res.shootingMode)
        }
        text.typeface = typeMedium
        text.textSize = sp(10.5f)
        text.textAlign = Paint.Align.LEFT
        val modeWidth = text.measureText(modeText) + dp(14f)
        val modeLeft = contentLeft + dp(56f)
        val modeTop = top + dp(10f)
        val modeBottom = top + dp(30f)
        modePillRect.set(modeLeft, modeTop, modeLeft + modeWidth, modeBottom)
        fill.color = Color.argb(28, 246, 196, 83)
        canvas.drawRoundRect(modePillRect, dp(10f), dp(10f), fill)
        stroke.color = Color.argb(150, 246, 196, 83)
        stroke.strokeWidth = dp(1f)
        stroke.pathEffect = null
        canvas.drawRoundRect(modePillRect, dp(10f), dp(10f), stroke)
        drawText(canvas, modeText, modeLeft + dp(7f), modeBottom - dp(6f), 10.5f, gold, true, Paint.Align.LEFT)

        val scene = res?.sceneText ?: "识别中"
        text.typeface = typeMedium
        text.textSize = sp(11.5f)
        val sceneW = text.measureText(scene)
        val pillRight = contentRight
        val pillLeft = pillRight - sceneW - dp(18f)
        val pillTop = top + dp(10f)
        val pillBottom = top + dp(30f)
        fill.color = Color.argb(36, 255, 255, 255)
        canvas.drawRoundRect(pillLeft, pillTop, pillRight, pillBottom, dp(10f), dp(10f), fill)
        drawText(canvas, scene, pillLeft + dp(9f), pillBottom - dp(6f), 11.5f, white, false, Paint.Align.LEFT)

        // Primary instruction (shrinks to fit)
        val primary = res?.primary ?: "准备中…"
        val secondary = res?.secondary ?: "把镜头对准想拍的人或景"
        drawFittedText(canvas, primary, contentLeft, top + dp(72f), contentRight - contentLeft, 23f, white, true)
        drawFittedText(canvas, secondary, contentLeft, top + dp(102f), contentRight - contentLeft, 13.5f, Color.argb(200, 255, 255, 255), false)
    }

    private fun modeLabel(mode: ShootingMode): String = when (mode) {
        ShootingMode.PORTRAIT -> "人像"
        ShootingMode.CHECKIN_LANDMARK -> "打卡·地标"
        ShootingMode.CHECKIN_ATMOSPHERE -> "打卡·氛围"
        ShootingMode.LANDSCAPE -> "风光"
        ShootingMode.FOOD -> "美食"
        ShootingMode.ARCHITECTURE -> "建筑"
        ShootingMode.NIGHT -> "夜景"
        ShootingMode.STREET -> "街拍"
    }

    private fun drawBottomChips(canvas: Canvas, res: GuidanceResult?) {
        val chips = res?.statuses ?: return
        if (chips.isEmpty()) return
        val left = dp(16f)
        val right = width - dp(16f)
        val n = chips.size
        val rows = if (n <= 5) 1 else 2
        val perRow = (n + rows - 1) / rows
        val gapX = dp(6f)
        val gapY = dp(5f)
        val rowH = dp(40f)
        val bottom = height - insetBottom - dp(18f)
        val top = bottom - rows * rowH - (rows - 1) * gapY

        for (row in 0 until rows) {
            val start = row * perRow
            val end = min(n, start + perRow)
            if (start >= end) continue
            val rowTop = top + row * (rowH + gapY)
            val rowBottom = rowTop + rowH
            val count = end - start
            val cw = (right - left - gapX * (count - 1)) / count
            for (i in start until end) {
                val chip = chips[i]
                val idx = i - start
                val l = left + idx * (cw + gapX)
                val r = l + cw
                fill.color = Color.argb(26, 255, 255, 255)
                canvas.drawRoundRect(l, rowTop, r, rowBottom, dp(11f), dp(11f), fill)
                val color = if (chip.ok) green else red
                stroke.color = Color.argb(170, Color.red(color), Color.green(color), Color.blue(color))
                stroke.strokeWidth = dp(1f)
                stroke.pathEffect = null
                canvas.drawRoundRect(l, rowTop, r, rowBottom, dp(11f), dp(11f), stroke)

                val label = "${chip.label} ${chip.detail}"
                drawFittedTextCentered(canvas, label, (l + r) / 2f, rowTop + dp(26f), cw - dp(8f), 12.5f, color, true)
            }
        }
    }

    private fun drawText(
        canvas: Canvas,
        value: String,
        x: Float,
        baselineY: Float,
        sizeSp: Float,
        color: Int,
        bold: Boolean,
        align: Paint.Align
    ) {
        text.typeface = if (bold) typeBold else typeNormal
        text.textSize = sp(sizeSp)
        text.color = color
        text.textAlign = align
        canvas.drawText(value, x, baselineY, text)
    }

    private fun drawFittedText(
        canvas: Canvas,
        value: String,
        x: Float,
        baselineY: Float,
        maxWidth: Float,
        maxSizeSp: Float,
        color: Int,
        bold: Boolean
    ) {
        var size = maxSizeSp
        text.typeface = if (bold) typeBold else typeNormal
        text.textSize = sp(size)
        while (size > 12f && text.measureText(value) > maxWidth) {
            size -= 0.5f
            text.textSize = sp(size)
        }
        text.color = color
        text.textAlign = Paint.Align.LEFT
        canvas.drawText(value, x, baselineY, text)
    }

    private fun drawFittedTextCentered(
        canvas: Canvas,
        value: String,
        centerX: Float,
        baselineY: Float,
        maxWidth: Float,
        maxSizeSp: Float,
        color: Int,
        bold: Boolean
    ) {
        var size = maxSizeSp
        text.typeface = if (bold) typeBold else typeNormal
        text.textSize = sp(size)
        while (size > 9f && text.measureText(value) > maxWidth) {
            size -= 0.5f
            text.textSize = sp(size)
        }
        text.color = color
        text.textAlign = Paint.Align.CENTER
        canvas.drawText(value, centerX, baselineY, text)
    }

    private fun fitCenter(aspect: Float, area: RectF, out: RectF): RectF {
        val areaW = area.width()
        val areaH = area.height()
        val w: Float
        val h: Float
        if (areaW / areaH > aspect) {
            h = areaH
            w = h * aspect
        } else {
            w = areaW
            h = w / aspect
        }
        val l = area.left + (areaW - w) / 2f
        val t = area.top + (areaH - h) / 2f
        out.set(l, t, l + w, t + h)
        return out
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity
}
