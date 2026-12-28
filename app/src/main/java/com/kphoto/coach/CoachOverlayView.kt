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
import android.view.View
import com.kphoto.coach.core.BodyPoint
import com.kphoto.coach.core.CoachPreset
import com.kphoto.coach.core.GuidanceResult
import com.kphoto.coach.core.PhotoLine
import com.kphoto.coach.core.ShootingMode
import com.kphoto.coach.core.Side
import kotlin.math.min
import kotlin.math.sqrt

/** Draw only photographic guides inside the actual preview. */
class CoachOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val gold = Color.parseColor("#FFD28A")
    private val green = Color.parseColor("#71E6C0")
    private val red = gold
    private val cyan = green
    var guidesVisible = true
        set(value) { field = value; invalidate() }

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

    private val tmpContent = RectF()
    private val tmpPreview = RectF()

    private var result: GuidanceResult? = null
    private var previewAspect = 4f / 3f
    fun update(result: GuidanceResult?, previewAspect: Float) {
        this.result = result
        this.previewAspect = previewAspect
        invalidate()
    }

    fun clear() = update(null, previewAspect)

    fun previewContentRect(out: RectF = RectF()): RectF {
        out.set(0f, 0f, width.toFloat(), height.toFloat())
        return out
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val res = result ?: return
        if (!guidesVisible || width == 0 || height == 0) return
        val pr = fitCenter(previewAspect.coerceIn(0.3f, 2.5f), previewContentRect(tmpContent), tmpPreview)
        canvas.save()
        canvas.clipRect(pr)
        drawThirds(canvas, pr)
        drawGuides(canvas, pr, res)
        if (res.preset == CoachPreset.PORTRAIT_TRIANGLE) drawBody(canvas, pr, res)
        drawLandmarkGuide(canvas, pr, res)
        drawExtraTargets(canvas, pr, res)
        drawLevel(canvas, pr, res)
        if (res.face != null) drawFaceAndTarget(canvas, pr, res)
        canvas.restore()
    }

    private fun drawThirds(canvas: Canvas, pr: RectF) {
        stroke.strokeWidth = dp(1f)
        stroke.color = Color.argb(64, 255, 255, 255)
        stroke.pathEffect = null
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
        stroke.strokeWidth = dp(1.25f)
        stroke.color = Color.argb(185, Color.red(cyan), Color.green(cyan), Color.blue(cyan))
        for (line: PhotoLine in res.guideSegments) {
            val x1 = pr.left + line.x1 * pr.width()
            val y1 = pr.top + line.y1 * pr.height()
            val x2 = pr.left + line.x2 * pr.width()
            val y2 = pr.top + line.y2 * pr.height()
            canvas.drawLine(x1, y1, x2, y2, stroke)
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
        val half = dp(45f)
        val halfH = dp(12f)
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
        canvas.drawCircle(cx + offset, cy, dp(3.5f), fill)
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
