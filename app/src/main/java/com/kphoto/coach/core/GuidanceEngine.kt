package com.kphoto.coach.core

import kotlin.math.abs
import kotlin.math.roundToInt

enum class Side { LEFT, RIGHT }

enum class SideMode { AUTO, LEFT, RIGHT }

/** Camera pitch relative to the subject: low = tilted up, high = tilted down. */
enum class AngleMode { LOW, EYE, HIGH }

/** Rough shot scale from face height / body landmarks. */
enum class ShotScale { FULL, HALF, CLOSE, SEVEN, MEDIUM }

/** Shooting presets distilled from K教摄影's public composition lessons. */
enum class ShootingMode {
    /** Classic portrait: subject on one third, looking room, headroom. */
    PORTRAIT,

    /** 打卡 · 地标: landmark on one upper third, person on the opposite lower third. */
    CHECKIN_LANDMARK,

    /** 打卡 · 氛围: environment fills the top half, person centred lower. */
    CHECKIN_ATMOSPHERE,

    LANDSCAPE,
    FOOD,
    ARCHITECTURE,
    NIGHT,
    STREET
}

/**
 * A face in view-normalized coordinates (0..1 across the visible preview).
 * [yaw] is ML Kit's headEulerAngleY: positive means the face is turned to the
 * subject's left / the image's right. [eyeLineY] is the normalized y of the
 * line between the eyes when facial landmarks are available.
 */
data class FaceGeometry(
    val cx: Float,
    val cy: Float,
    val w: Float,
    val h: Float,
    val yaw: Float = 0f,
    val eyeLineY: Float? = null
)

data class SceneContext(
    val rollDeg: Float = 0f,
    val brightness: Float = 0.5f,
    val faceLuma: Float? = null,
    val labels: List<String> = emptyList(),
    /** Device pitch in degrees; positive = camera tilted up (low angle). */
    val pitchDeg: Float = 0f,
    /** Effective zoom ratio sent to the camera (1.0 = 1x). */
    val zoomRatio: Float = 1f,
    /** Optional body landmarks from ML Kit Pose. */
    val body: BodyGeometry? = null,
    /** Optional traditional image features (lines, clarity, colour, balance...). */
    val image: ImageFeatures = ImageFeatures()
)

data class StatusChip(
    val label: String,
    val detail: String,
    val ok: Boolean
)

data class GuidanceResult(
    val targetSide: Side,
    val targetX: Float,
    val targetY: Float,
    val primary: String,
    val secondary: String,
    val allGood: Boolean,
    val statuses: List<StatusChip>,
    val face: FaceGeometry?,
    val sceneText: String,
    val sideMode: SideMode,
    val levelOk: Boolean,
    val rollDeg: Float,
    val shootingMode: ShootingMode = ShootingMode.PORTRAIT,
    val angleMode: AngleMode = AngleMode.EYE,
    val shotScale: ShotScale = ShotScale.HALF,
    val preset: CoachPreset = CoachPreset.AUTO,
    val composition: CompositionMethod = CompositionMethod.THIRDS,
    /** Extra guide lines on the preview (composition / leading lines / frame). */
    val guideSegments: List<PhotoLine> = emptyList(),
    /** Extra targets besides the main target ring (e.g. four thirds intersections). */
    val extraTargets: List<PhotoPoint> = emptyList(),
    /** All non-blocking tips; overlay rotates through them while the composition holds. */
    val tips: List<String> = emptyList(),
    val checklist: List<ChecklistItem> = emptyList(),
    val body: BodyGeometry? = null,
    val features: ImageFeatures = ImageFeatures(),
    val oblique: Boolean = false
)

/**
 * Pure-Kotlin composition coach. No Android dependencies so the rules can be
 * unit-tested on the JVM.
 *
 * v1.0 implements all 34 distilled K教摄影 rules that are feasible with
 * on-device signals: face geometry (ML Kit face), body landmarks (ML Kit pose)
 * and traditional image features (FrameFeatureAnalyzer). Every rule is either
 * an Issue, a tip, a status chip, a guide line or a preset.
 */
class GuidanceEngine {

    companion object {
        const val TARGET_Y = 0.33f
        const val TARGET_Y_CHECKIN = 0.56f
        const val CENTER_TARGET_Y = 0.38f
        const val TARGET_X_CENTER = 0.5f
        const val THIRD = 1f / 3f
        const val POS_TOL_X = 0.055f
        const val POS_TOL_Y = 0.07f
        const val FACE_MIN_H = 0.17f
        const val FACE_MAX_H = 0.46f
        const val CHECKIN_FACE_MIN_H = 0.08f
        const val CHECKIN_FACE_MAX_H = 0.28f
        const val HEADROOM_MIN = 0.05f
        const val HEADROOM_MAX = 0.25f
        const val LEVEL_TOL_DEG = 2.5f

        const val ANGLE_ON_DEG = 12f
        const val ANGLE_OFF_DEG = 8f
        const val HALF_MAX_H = 0.30f
        const val HALF_TELE_ZOOM = 1.8f
        const val HIGH_FULL_MAX_ZOOM = 1.2f
        const val LOW_FRONTAL_YAW = 15f
        const val WIDE_ZOOM_THRESHOLD = 0.99f
        const val EDGE_MARGIN = 0.03f

        /** Head yaw (degrees) needed to switch the target side for looking room. */
        const val GAZE_YAW_ON = 12f
        const val GAZE_YAW_OFF = 8f

        const val TEXT_HOLD_MS = 300L
        const val FACE_LOST_MS = 450L
        const val SMOOTH_ALPHA = 0.45f

        /** Feature-analysis thresholds (calibrated for FrameFeatureAnalyzer output 0..1). */
        const val CLARITY_MIN = 0.12f
        const val CLUTTER_MAX = 0.22f
        const val MAX_COLORS = 4
        const val SYMMETRY_MIN = 0.80f
        const val LEADING_STRENGTH = 0.50f
        const val OBLIQUE_MIN_DEG = 20f
        const val OBLIQUE_MAX_DEG = 45f
    }

    private enum class IssueKind {
        DISTANCE, POSITION, GAZE, WIDE_EDGE, HEADROOM, ANGLE, LEVEL, LIGHT,
        CROP, HEAD_OVERLAP, EYE_LINE, COLOR, BACKGROUND, CLARITY, LEADING, COMPOSITION
    }

    private data class Issue(val kind: IssueKind, val text: String)

    /** Current shooting preset (also drives [shootingMode]). */
    var shootingMode: ShootingMode = ShootingMode.PORTRAIT
        private set

    /** Current top-pill preset; use [selectPreset] to change. */
    var preset: CoachPreset = CoachPreset.AUTO
        private set

    private var sideMode = SideMode.AUTO
    private var side = Side.RIGHT
    private var sideInitialized = false

    private var smoothedFace: FaceGeometry? = null
    private var lastFaceAt = 0L
    private var gazeSide: Side? = null
    private var angleMode: AngleMode = AngleMode.EYE

    private var currentPrimary: String? = null
    private var pendingPrimary: String? = null
    private var pendingSince = 0L

    /** AUTO -> LEFT -> RIGHT -> AUTO. Resets smoothing so the target flips immediately. */
    fun cycleSideMode(): SideMode {
        sideMode = when (sideMode) {
            SideMode.AUTO -> SideMode.LEFT
            SideMode.LEFT -> SideMode.RIGHT
            SideMode.RIGHT -> SideMode.AUTO
        }
        resetTracking()
        return sideMode
    }

    /** Legacy cycle retained for the old mode pill: PORTRAIT -> LANDMARK -> ATMOSPHERE -> PORTRAIT. */
    fun cycleShootingMode(): ShootingMode {
        val next = when (shootingMode) {
            ShootingMode.PORTRAIT -> ShootingMode.CHECKIN_LANDMARK
            ShootingMode.CHECKIN_LANDMARK -> ShootingMode.CHECKIN_ATMOSPHERE
            else -> ShootingMode.PORTRAIT
        }
        selectPreset(
            when (next) {
                ShootingMode.CHECKIN_LANDMARK -> CoachPreset.CHECKIN_LANDMARK
                ShootingMode.CHECKIN_ATMOSPHERE -> CoachPreset.CHECKIN_ATMOSPHERE
                else -> CoachPreset.AUTO
            }
        )
        return shootingMode
    }

    /** Choose a preset from the mode dialog. */
    fun selectPreset(newPreset: CoachPreset) {
        preset = newPreset
        shootingMode = newPreset.shootingMode
        obliqueMode = newPreset.oblique
        resetTracking()
    }

    /** Cycle all presets; used by the top pill as a quick alternative to the preset list. */
    fun cyclePreset(): CoachPreset {
        val all = CoachPreset.values()
        selectPreset(all[(preset.ordinal + 1) % all.size])
        return preset
    }

    fun reset() {
        sideMode = SideMode.AUTO
        side = Side.RIGHT
        resetTracking()
        angleMode = AngleMode.EYE
        lastFaceAt = 0L
        selectPreset(CoachPreset.AUTO)
    }

    private fun resetTracking() {
        sideInitialized = false
        smoothedFace = null
        gazeSide = null
        currentPrimary = null
        pendingPrimary = null
        pendingSince = 0L
    }

    private var obliqueMode = false

    private val isSceneMode: Boolean
        get() = shootingMode != ShootingMode.PORTRAIT &&
            shootingMode != ShootingMode.CHECKIN_LANDMARK &&
            shootingMode != ShootingMode.CHECKIN_ATMOSPHERE

    fun update(face: FaceGeometry?, ctx: SceneContext, nowMs: Long): GuidanceResult {
        val sceneText = sceneLabel(face != null, ctx.labels)
        val rollOk = abs(ctx.rollDeg) <= LEVEL_TOL_DEG
        val targetYBase = targetYForMode()
        val angleNow = classifyAngle(ctx.pitchDeg)

        if (isSceneMode) {
            return updateScene(ctx, angleNow, nowMs, sceneText)
        }

        if (face == null) {
            smoothedFace = null
            gazeSide = null
            val noFaceComposition = when {
                preset.composition != CompositionMethod.AUTO -> preset.composition
                else -> suggestComposition(ctx.image, ShotScale.HALF)
            }
            val centered = noFaceComposition == CompositionMethod.CENTER ||
                noFaceComposition == CompositionMethod.SYMMETRY
            val primary = settlePrimary("把人物放进画面", nowMs)
            val targetX = if (centered) TARGET_X_CENTER else noFaceTargetX()
            val targetY = if (centered) CENTER_TARGET_Y else targetYBase
            val noFaceGuides = when (noFaceComposition) {
                CompositionMethod.CENTER, CompositionMethod.SYMMETRY ->
                    listOf(PhotoLine(0.5f, 0f, 0.5f, 1f, 0.8f))
                CompositionMethod.FOREGROUND ->
                    listOf(PhotoLine(0f, 0.82f, 1f, 0.82f, 0.8f))
                CompositionMethod.FRAMING -> listOf(
                    PhotoLine(0.12f, 0.14f, 0.88f, 0.14f, 0.75f),
                    PhotoLine(0.88f, 0.14f, 0.88f, 0.86f, 0.75f),
                    PhotoLine(0.88f, 0.86f, 0.12f, 0.86f, 0.75f),
                    PhotoLine(0.12f, 0.86f, 0.12f, 0.14f, 0.75f)
                )
                else -> emptyList()
            }
            val statuses = mutableListOf(
                StatusChip("位置", "未检测到", false),
                StatusChip("距离", "—", false)
            )
            if (shootingMode == ShootingMode.PORTRAIT) {
                statuses += StatusChip("留白", "—", false)
            }
            statuses += StatusChip(
                "水平",
                if (rollOk) "✓" else "${abs(ctx.rollDeg).roundToInt()}°",
                rollOk
            )
            if (shootingMode == ShootingMode.PORTRAIT) {
                statuses += StatusChip("视线", "—", false)
            }
            return GuidanceResult(
                targetSide = side,
                targetX = targetX,
                targetY = targetY,
                primary = primary,
                secondary = noFaceHint(),
                allGood = false,
                statuses = statuses,
                face = null,
                sceneText = sceneText,
                sideMode = sideMode,
                levelOk = rollOk,
                rollDeg = ctx.rollDeg,
                shootingMode = shootingMode,
                angleMode = angleNow,
                shotScale = ShotScale.HALF,
                preset = preset,
                composition = noFaceComposition,
                guideSegments = noFaceGuides,
                tips = listOf(noFaceHint()),
                features = ctx.image,
                oblique = obliqueMode
            )
        }

        val previous = smoothedFace
        val smooth = if (previous == null || nowMs - lastFaceAt > FACE_LOST_MS) {
            face
        } else {
            val eye = if (face.eyeLineY != null && previous.eyeLineY != null) {
                lerp(previous.eyeLineY, face.eyeLineY, SMOOTH_ALPHA)
            } else {
                face.eyeLineY ?: previous.eyeLineY
            }
            FaceGeometry(
                cx = lerp(previous.cx, face.cx, SMOOTH_ALPHA),
                cy = lerp(previous.cy, face.cy, SMOOTH_ALPHA),
                w = lerp(previous.w, face.w, SMOOTH_ALPHA),
                h = lerp(previous.h, face.h, SMOOTH_ALPHA),
                yaw = lerp(previous.yaw, face.yaw, SMOOTH_ALPHA),
                eyeLineY = eye
            )
        }
        smoothedFace = smooth
        lastFaceAt = nowMs

        val shotScale = shotScaleFor(smooth.h, ctx.body)
        if (shootingMode == ShootingMode.PORTRAIT && obliqueMode) {
            return updateOblique(smooth, ctx, nowMs, sceneText, angleNow, shotScale, rollOk)
        }

        val frontal = abs(smooth.yaw) <= LOW_FRONTAL_YAW
        val wideActive = ctx.zoomRatio < WIDE_ZOOM_THRESHOLD
        val nearEdge = smooth.cx - smooth.w / 2f < EDGE_MARGIN ||
            smooth.cx + smooth.w / 2f > 1f - EDGE_MARGIN ||
            smooth.cx < 0.16f || smooth.cx > 0.84f

        // Looking-room side with hysteresis: when the subject turns left/right,
        // the target moves to the opposite side so there is space in front of
        // the face. Facing the camera leaves the side decision to position.
        val gazeNow = when {
            smooth.yaw > GAZE_YAW_ON -> Side.LEFT
            smooth.yaw < -GAZE_YAW_ON -> Side.RIGHT
            gazeSide == Side.LEFT && smooth.yaw > GAZE_YAW_OFF -> Side.LEFT
            gazeSide == Side.RIGHT && smooth.yaw < -GAZE_YAW_OFF -> Side.RIGHT
            else -> null
        }
        gazeSide = gazeNow

        if (shootingMode != ShootingMode.CHECKIN_ATMOSPHERE) {
            side = when (sideMode) {
                SideMode.LEFT -> Side.LEFT
                SideMode.RIGHT -> Side.RIGHT
                SideMode.AUTO -> {
                    if (shootingMode == ShootingMode.PORTRAIT && gazeNow != null) {
                        sideInitialized = true
                        side = gazeNow
                    } else if (!sideInitialized) {
                        sideInitialized = true
                        side = when {
                            smooth.cx < 0.45f -> Side.LEFT
                            smooth.cx > 0.55f -> Side.RIGHT
                            shootingMode == ShootingMode.PORTRAIT && smooth.yaw > GAZE_YAW_OFF -> Side.LEFT
                            shootingMode == ShootingMode.PORTRAIT && smooth.yaw < -GAZE_YAW_OFF -> Side.RIGHT
                            else -> Side.RIGHT
                        }
                    } else {
                        if (smooth.cx < 0.45f) side = Side.LEFT
                        else if (smooth.cx > 0.55f) side = Side.RIGHT
                    }
                    side
                }
            }
        }

        val composition = when {
            shootingMode != ShootingMode.PORTRAIT -> CompositionMethod.THIRDS
            preset.composition != CompositionMethod.AUTO -> preset.composition
            else -> suggestComposition(ctx.image, shotScale)
        }
        val centered = shootingMode == ShootingMode.PORTRAIT &&
            (composition == CompositionMethod.CENTER || composition == CompositionMethod.SYMMETRY)

        val targetX = when {
            shootingMode == ShootingMode.CHECKIN_ATMOSPHERE -> TARGET_X_CENTER
            centered -> TARGET_X_CENTER
            else -> targetXFor(side)
        }
        val targetY = targetYFor(mode = shootingMode, composition = composition, shot = shotScale, face = smooth)
        val dx = targetX - smooth.cx
        val dy = targetY - smooth.cy

        val posOkX = abs(dx) <= POS_TOL_X
        val posOkY = abs(dy) <= POS_TOL_Y
        val posOk = posOkX && posOkY

        val minH = if (shootingMode == ShootingMode.PORTRAIT) FACE_MIN_H else CHECKIN_FACE_MIN_H
        val maxH = if (shootingMode == ShootingMode.PORTRAIT) FACE_MAX_H else CHECKIN_FACE_MAX_H
        val tooFar = smooth.h < minH
        val tooClose = smooth.h > maxH
        val sizeOk = !tooFar && !tooClose

        val headroom = smooth.cy - smooth.h / 2f
        val headroomOk = shootingMode != ShootingMode.PORTRAIT ||
            headroom in HEADROOM_MIN..HEADROOM_MAX

        // Last line of defence (e.g. the photographer forced the opposite side):
        // if the face points out of the frame, the looking room is on the wrong
        // side even though the face itself sits on a third.
        val gazeOutward = shootingMode == ShootingMode.PORTRAIT &&
            abs(smooth.yaw) > GAZE_YAW_ON &&
            ((side == Side.LEFT && smooth.yaw < 0f) || (side == Side.RIGHT && smooth.yaw > 0f))
        val gazeOk = shootingMode != ShootingMode.PORTRAIT || !gazeOutward
        val wideEdgeIssue = shootingMode == ShootingMode.PORTRAIT && wideActive && nearEdge
        val lowAngleIssue = shootingMode == ShootingMode.PORTRAIT &&
            angleNow == AngleMode.LOW && frontal
        val highAngleIssue = shootingMode == ShootingMode.PORTRAIT &&
            needsHighAngleAdjust(angleNow, shotScale, ctx.zoomRatio)

        val backlit = ctx.faceLuma != null &&
            ctx.brightness - ctx.faceLuma > 0.12f && ctx.faceLuma < 0.42f
        val dark = ctx.brightness < 0.20f

        val image = ctx.image
        val featureActive = shootingMode == ShootingMode.PORTRAIT
        val cropIssues = if (featureActive && ctx.body != null) {
            cropIssuesFor(ctx.body, smooth, shotScale)
        } else emptyList()
        val eyeLineIssue = featureActive && composition == CompositionMethod.THIRDS &&
            shotScale == ShotScale.CLOSE && smooth.eyeLineY != null &&
            abs(smooth.eyeLineY - THIRD) > 0.07f
        val headOverlapIssue = featureActive && image.available &&
            image.lines.any { it.strength >= 0.25f && it.crosses(
                smooth.cx - smooth.w * 0.55f, smooth.cy - smooth.h * 0.60f,
                smooth.cx + smooth.w * 0.55f, smooth.cy + smooth.h * 0.55f
            ) }
        val clarityBad = featureActive && image.available && image.clarity < CLARITY_MIN
        val colorBad = featureActive && image.available && image.dominantColors > MAX_COLORS
        val backgroundBad = featureActive && image.available && image.backgroundClutter > CLUTTER_MAX
        val leadingMissing = featureActive && composition == CompositionMethod.LEADING &&
            (!image.available || image.lines.isEmpty())
        val compositionOk = !leadingMissing

        // Ordered by what the photographer should fix first.
        val issues = mutableListOf<Issue>()
        if (tooFar) issues += Issue(IssueKind.DISTANCE, distanceIssueText(tooFar = true))
        else if (tooClose) issues += Issue(IssueKind.DISTANCE, distanceIssueText(tooFar = false))
        if (!posOk) issues += Issue(IssueKind.POSITION, positionText(dx, dy))
        if (gazeOutward) issues += Issue(IssueKind.GAZE, "视线没留白，换一侧或看向内侧")
        if (wideEdgeIssue) issues += Issue(IssueKind.WIDE_EDGE, "广角别把人头放边缘，退回 1x 或拉远")
        if (shootingMode == ShootingMode.PORTRAIT && sizeOk && posOkY && !headroomOk) {
            issues += Issue(
                IssueKind.HEADROOM,
                if (headroom > HEADROOM_MAX) "头顶留白太多，镜头往下压一点"
                else "头顶太挤，镜头抬高一点"
            )
        }
        issues += cropIssues
        if (eyeLineIssue) issues += Issue(IssueKind.EYE_LINE, "特写把眼睛放到上三分线")
        if (headOverlapIssue) issues += Issue(IssueKind.HEAD_OVERLAP, "头部和线条重叠：平移一步或换个角度")
        if (clarityBad) issues += Issue(IssueKind.CLARITY, "画面发虚：拿稳手机，点一下主体对焦")
        if (colorBad) issues += Issue(IssueKind.COLOR, "颜色太多：靠近主体，只留 2–3 种主色")
        if (backgroundBad) issues += Issue(IssueKind.BACKGROUND, "背景太乱：靠近主体、换角度或用长焦虚化")
        if (leadingMissing) issues += Issue(IssueKind.LEADING, "引导线构图：找一条通向人物的线")
        if (lowAngleIssue) issues += Issue(IssueKind.ANGLE, "低机位正脸易双下巴：侧脸或抬下巴")
        if (highAngleIssue) {
            issues += Issue(
                IssueKind.ANGLE,
                if (shotScale == ShotScale.FULL) "高机位全身：改用 0.6–1x 广角"
                else "高机位半身：切 2x 防头大"
            )
        }
        if (!rollOk) issues += Issue(IssueKind.LEVEL, levelText(ctx.rollDeg))
        if (backlit) issues += Issue(IssueKind.LIGHT, "脸部偏暗，可能逆光，转向光源")
        else if (dark) issues += Issue(IssueKind.LIGHT, "画面偏暗，找个亮一点的地方")

        val allGood = issues.isEmpty()
        val candidate = issues.firstOrNull()?.text ?: allGoodText()
        val primary = settlePrimary(candidate, nowMs)

        val allTips = mutableListOf<String>()
        // Legacy tips first so the historical card copy stays stable when no new signals exist.
        if (shootingMode == ShootingMode.PORTRAIT) {
            when (angleNow) {
                AngleMode.LOW -> if (!frontal) allTips += "低机位保持侧脸抬下巴"
                AngleMode.HIGH -> when (shotScale) {
                    ShotScale.FULL -> allTips += "高机位全身用广角"
                    ShotScale.HALF, ShotScale.SEVEN -> allTips += "高机位半身用长焦"
                    ShotScale.CLOSE, ShotScale.MEDIUM -> allTips += "高机位特写用长焦"
                }
                AngleMode.EYE -> allTips += "平拍摆点动作"
            }
        }
        if (shootingMode == ShootingMode.PORTRAIT) {
            if ((shotScale == ShotScale.HALF || shotScale == ShotScale.SEVEN) && ctx.zoomRatio < HALF_TELE_ZOOM) {
                allTips += "半身用 2x"
            }
            if ((shotScale == ShotScale.CLOSE || shotScale == ShotScale.MEDIUM) && ctx.zoomRatio < HALF_TELE_ZOOM) {
                allTips += "特写试 2x"
            }
        }
        if (shootingMode == ShootingMode.PORTRAIT && composition != CompositionMethod.THIRDS) {
            allTips += compositionTip(composition)
        }
        addFeatureTips(ctx, smooth, shotScale, composition, allTips)

        val secondary = when {
            issues.size >= 2 -> issues[1].text
            issues.size == 1 -> singleIssueSecondary(issues[0], gazeNow, angleNow, shotScale)
            else -> allTips.take(2).joinToString(" · ").ifEmpty { allGoodHint() }
        }
        val tips = if (allGood) {
            allTips.distinct().ifEmpty { listOf(allGoodHint()) }
        } else {
            (listOf(secondary) + allTips).distinct()
        }

        val posDetail = when {
            !posOkX -> if (dx > 0f) "偏左" else "偏右"
            !posOkY -> if (dy < 0f) "偏低" else "偏高"
            else -> "✓"
        }
        val distanceDetail = when {
            tooFar -> "太远"
            tooClose -> "太近"
            else -> "✓"
        }
        val headroomDetail = when {
            headroom > HEADROOM_MAX -> "偏多"
            headroom < HEADROOM_MIN -> "偏少"
            else -> "✓"
        }
        val levelDetail = if (rollOk) "✓" else "${abs(ctx.rollDeg).roundToInt()}°"
        val gazeDetail = when {
            abs(smooth.yaw) <= GAZE_YAW_ON -> "✓"
            gazeOutward -> "没留"
            else -> "✓"
        }

        val statuses = mutableListOf(
            StatusChip("位置", posDetail, posOk),
            StatusChip("距离", distanceDetail, sizeOk)
        )
        if (shootingMode == ShootingMode.PORTRAIT) {
            statuses += StatusChip("留白", headroomDetail, headroomOk)
        }
        statuses += StatusChip("水平", levelDetail, rollOk)
        if (shootingMode == ShootingMode.PORTRAIT) {
            statuses += StatusChip("视线", gazeDetail, gazeOk)
            if (angleNow != AngleMode.EYE) {
                val angleOk = !lowAngleIssue && !highAngleIssue
                statuses += StatusChip(
                    "机位",
                    if (angleNow == AngleMode.LOW) "仰拍" else "俯拍",
                    angleOk
                )
            }
            if (wideActive) {
                statuses += StatusChip("焦段", "广角", !wideEdgeIssue)
            }
            if (composition != CompositionMethod.THIRDS) {
                statuses += StatusChip("构图", compositionShort(composition), compositionOk)
            }
            if (image.available) {
                statuses += StatusChip("清晰", if (clarityBad) "糊" else "✓", !clarityBad)
                statuses += StatusChip(
                    "颜色",
                    if (image.dominantColors <= MAX_COLORS) "✓" else "${image.dominantColors}色",
                    !colorBad
                )
                if (backgroundBad) statuses += StatusChip("背景", "乱", false)
            }
        }
        val finalStatuses = statuses.take(10)

        val checklist = if (featureActive && (image.available || ctx.body != null)) {
            val cropOk = cropIssues.isEmpty()
            listOf(
                ChecklistItem("主体", !tooFar && !tooClose && posOk && !gazeOutward && cropOk),
                ChecklistItem("光线", !backlit && !dark),
                ChecklistItem("瞬间", true),
                ChecklistItem("视角", !lowAngleIssue && !highAngleIssue && !eyeLineIssue),
                ChecklistItem("关联", !headOverlapIssue && !backgroundBad),
                ChecklistItem("减法", !colorBad && !backgroundBad && !headOverlapIssue)
            )
        } else emptyList()

        val guideSegments = if (shootingMode == ShootingMode.PORTRAIT) {
            buildGuides(composition, ctx, smooth, side, targetX, targetY)
        } else emptyList()
        val extraTargets = if (shootingMode == ShootingMode.PORTRAIT &&
            composition == CompositionMethod.THIRDS && shotScale == ShotScale.FULL
        ) {
            listOf(
                PhotoPoint(THIRD, THIRD), PhotoPoint(2f * THIRD, THIRD),
                PhotoPoint(THIRD, 2f * THIRD), PhotoPoint(2f * THIRD, 2f * THIRD)
            )
        } else emptyList()

        return GuidanceResult(
            targetSide = side,
            targetX = targetX,
            targetY = targetY,
            primary = primary,
            secondary = secondary,
            allGood = allGood,
            statuses = finalStatuses,
            face = smooth,
            sceneText = sceneText,
            sideMode = sideMode,
            levelOk = rollOk,
            rollDeg = ctx.rollDeg,
            shootingMode = shootingMode,
            angleMode = angleNow,
            shotScale = shotScale,
            preset = preset,
            composition = composition,
            guideSegments = guideSegments,
            extraTargets = extraTargets,
            tips = tips,
            checklist = checklist,
            body = ctx.body,
            features = image,
            oblique = false
        )
    }

    // ---------------------------------------------------------------------
    // Oblique ("打破横平竖直") mode
    // ---------------------------------------------------------------------

    private fun updateOblique(
        smooth: FaceGeometry,
        ctx: SceneContext,
        nowMs: Long,
        sceneText: String,
        angleNow: AngleMode,
        shotScale: ShotScale,
        rollOk: Boolean
    ): GuidanceResult {
        val tiltOn = abs(ctx.rollDeg) in OBLIQUE_MIN_DEG..OBLIQUE_MAX_DEG
        val targetX = THIRD
        val targetY = 2f * THIRD
        val dx = targetX - smooth.cx
        val dy = targetY - smooth.cy
        val posOkX = abs(dx) <= POS_TOL_X
        val posOkY = abs(dy) <= POS_TOL_Y
        val posOk = posOkX && posOkY
        val tooFar = smooth.h < FACE_MIN_H
        val tooClose = smooth.h > FACE_MAX_H
        val sizeOk = !tooFar && !tooClose

        val issues = mutableListOf<Issue>()
        if (!tiltOn) issues += Issue(IssueKind.LEVEL, "斜构图：把手机倾斜 20–45°")
        if (tooFar) issues += Issue(IssueKind.DISTANCE, distanceIssueText(tooFar = true))
        else if (tooClose) issues += Issue(IssueKind.DISTANCE, distanceIssueText(tooFar = false))
        if (!posOk) issues += Issue(IssueKind.POSITION, positionText(dx, dy))

        val allGood = issues.isEmpty()
        val candidate = issues.firstOrNull()?.text ?: "斜构图不错，可以拍"
        val primary = settlePrimary(candidate, nowMs)
        val secondary = when {
            issues.size >= 2 -> issues[1].text
            issues.size == 1 -> when (issues[0].kind) {
                IssueKind.LEVEL -> "想拍动感、冲击力时，可以刻意倾斜"
                IssueKind.POSITION -> "让人物落在左下三分线，身体贴对角线"
                else -> "跟着标记和箭头调整"
            }
            else -> "手机略抬仰拍，侧身与对角线平行，头顶留空间"
        }
        val statuses = listOf(
            StatusChip("位置", if (posOk) "✓" else if (!posOkX) (if (dx > 0f) "偏左" else "偏右") else "偏高", posOk),
            StatusChip("距离", if (sizeOk) "✓" else if (tooFar) "太远" else "太近", sizeOk),
            StatusChip("水平", if (rollOk) "✓" else "${abs(ctx.rollDeg).roundToInt()}°", rollOk),
            StatusChip("斜拍", if (tiltOn) "20–45°" else "0°", tiltOn)
        )
        val tips = listOf(
            secondary,
            "手机略抬仰拍，侧身与对角线平行，头顶留空间",
            "倾斜 20–45°；背景简单、主体明确时更稳"
        ).distinct()
        val checklist = if (ctx.image.available || ctx.body != null) {
            listOf(
                ChecklistItem("主体", posOk && sizeOk),
                ChecklistItem("光线", ctx.faceLuma == null || !(ctx.brightness - ctx.faceLuma > 0.12f && ctx.faceLuma < 0.42f)),
                ChecklistItem("瞬间", true),
                ChecklistItem("视角", tiltOn),
                ChecklistItem("关联", true),
                ChecklistItem("减法", ctx.image.available && ctx.image.dominantColors <= MAX_COLORS)
            )
        } else emptyList()
        return GuidanceResult(
            targetSide = Side.LEFT,
            targetX = targetX,
            targetY = targetY,
            primary = primary,
            secondary = secondary,
            allGood = allGood,
            statuses = statuses,
            face = smooth,
            sceneText = sceneText,
            sideMode = sideMode,
            levelOk = rollOk,
            rollDeg = ctx.rollDeg,
            shootingMode = ShootingMode.PORTRAIT,
            angleMode = angleNow,
            shotScale = shotScale,
            preset = CoachPreset.OBLIQUE,
            composition = CompositionMethod.DIAGONAL,
            guideSegments = listOf(PhotoLine(1f, 0f, 0f, 1f, 0.9f)),
            extraTargets = listOf(PhotoPoint(targetX, targetY)),
            tips = tips,
            checklist = checklist,
            body = ctx.body,
            features = ctx.image,
            oblique = true
        )
    }

    // ---------------------------------------------------------------------
    // Scene presets (LANDSCAPE / FOOD / ARCHITECTURE / NIGHT / STREET)
    // ---------------------------------------------------------------------

    private fun updateScene(
        ctx: SceneContext,
        angleNow: AngleMode,
        nowMs: Long,
        sceneText: String
    ): GuidanceResult {
        val rollOk = abs(ctx.rollDeg) <= LEVEL_TOL_DEG
        val image = ctx.image
        val issues = mutableListOf<Issue>()
        val tips = mutableListOf<String>()
        val statuses = mutableListOf<StatusChip>()
        var goodText = "构图不错，可以拍"
        var guide: List<PhotoLine> = emptyList()
        var targets: List<PhotoPoint> = emptyList()

        statuses += StatusChip("水平", if (rollOk) "✓" else "${abs(ctx.rollDeg).roundToInt()}°", rollOk)
        if (!rollOk) issues += Issue(IssueKind.LEVEL, levelText(ctx.rollDeg))

        when (shootingMode) {
            ShootingMode.LANDSCAPE -> {
                val horizon = image.horizonY
                val onThird = horizon != null && (
                    abs(horizon - THIRD) <= 0.06f || abs(horizon - 2f * THIRD) <= 0.06f
                    )
                val tooHigh = horizon != null && horizon < 0.20f
                val tooLow = horizon != null && horizon > 0.80f
                if (!image.available) {
                    issues += Issue(IssueKind.COMPOSITION, "风光：先找地平线，放入上/下三分线")
                    statuses += StatusChip("构图", "—", false)
                } else if (horizon == null) {
                    statuses += StatusChip("构图", "三分", true)
                } else {
                    statuses += StatusChip("构图", if (onThird) "三分" else "偏", onThird)
                    if (!onThird) {
                        issues += Issue(
                            IssueKind.COMPOSITION,
                            when {
                                tooHigh -> "地平线太高：镜头往上抬，给前景留空间"
                                tooLow -> "地平线太低：镜头往下压一点"
                                else -> "地平线移到上/下三分线"
                            }
                        )
                    }
                }
                goodText = "风光构图不错，可以拍"
                tips += "强调天空→地平线放下 1/3；强调地面→地平线放上 1/3"
                tips += "加入前景、引导线或对称，广角低机位让画面更有纵深"
                tips += "水平线保持平直，不要为了夸张刻意倾斜"
                guide = listOf(
                    PhotoLine(0f, THIRD, 1f, THIRD, 0.75f),
                    PhotoLine(0f, 2f * THIRD, 1f, 2f * THIRD, 0.75f)
                ) + if (horizon != null) {
                    listOf(PhotoLine(0f, horizon, 1f, horizon, 0.9f))
                } else emptyList()
                targets = listOf(
                    PhotoPoint(THIRD, THIRD), PhotoPoint(2f * THIRD, THIRD),
                    PhotoPoint(THIRD, 2f * THIRD), PhotoPoint(2f * THIRD, 2f * THIRD)
                )
                if (image.available && image.topWeight > 0.62f) {
                    tips += "上方有元素：蹲低仰拍把它带进画面"
                } else if (image.available && image.topWeight < 0.38f) {
                    tips += "背景偏低：俯拍更干净"
                }
                if (image.available && image.symmetry >= SYMMETRY_MIN && image.backgroundClutter > 0.03f) {
                    tips += "有明显对称：把中轴放画面中间"
                }
                if (image.available && image.lines.isNotEmpty()) {
                    tips += "引导线：让道路/栏杆/海岸线通向远方"
                }
            }

            ShootingMode.FOOD -> {
                val colorBad = image.available && image.dominantColors > 4
                val compOk = !colorBad
                statuses += StatusChip("构图", if (image.available) (if (colorBad) "颜色多" else "✓") else "—", compOk)
                if (colorBad) issues += Issue(IssueKind.COLOR, "颜色太多：让主题只留 2–3 种主色")
                goodText = "美食构图不错，可以拍"
                tips += "俯拍 45° 或 90°，加入夹菜、倒汁的动作"
                tips += "颜色别超过 3 种，背景干净"
                tips += "留白放在食物或筷子朝向的一侧"
                guide = listOf(PhotoLine(0f, THIRD, 1f, THIRD, 0.6f), PhotoLine(0f, 2f * THIRD, 1f, 2f * THIRD, 0.6f))
                targets = listOf(PhotoPoint(THIRD, THIRD), PhotoPoint(2f * THIRD, THIRD))
            }

            ShootingMode.ARCHITECTURE -> {
                val symmetric = image.available && image.symmetry >= SYMMETRY_MIN
                statuses += StatusChip("构图", if (image.available) (if (symmetric) "对称" else "✓") else "—", true)
                goodText = if (symmetric) "建筑对称：把中轴放中间" else "建筑构图不错，可以拍"
                tips += "低机位 + 广角，让线条汇聚"
                tips += "找对称、框架或引导线"
                tips += "画面里只留 1 个最强的几何元素"
                guide = listOf(PhotoLine(0.5f, 0f, 0.5f, 1f, 0.7f)) + image.lines.take(2).map { it.copy(strength = 0.9f) }
            }

            ShootingMode.NIGHT -> {
                statuses += StatusChip("构图", "点线面", true)
                goodText = "夜景：找灯光做点/线，稳住手机"
                tips += "找一组灯光做点、线、面，别让整张画面死黑"
                tips += "用栏杆或桌面稳定手机；专业模式可延长快门"
                tips += "避开强光直射镜头，防止眩光"
                guide = image.lines.take(3).map { it.copy(strength = 0.9f) }
            }

            ShootingMode.STREET -> {
                statuses += StatusChip("构图", "等待", true)
                goodText = "街拍：先构好图，等人物走进画面"
                tips += "先构好背景，等人物走到三分点或引导线交点"
                tips += "用前景、框架、引导线增加层次"
                tips += "人物不是主角也没关系，光影和影子就是主体"
                guide = image.lines.take(3).map { it.copy(strength = 0.9f) }
            }

            else -> Unit
        }

        val allGood = issues.isEmpty()
        val candidate = issues.firstOrNull()?.text ?: goodText
        val primary = settlePrimary(candidate, nowMs)
        val secondary = when {
            issues.size >= 2 -> issues[1].text
            issues.size == 1 -> when (issues[0].kind) {
                IssueKind.LEVEL -> "想拍动感、冲击力时，可以刻意倾斜"
                IssueKind.COLOR -> "一张照片不超过 2–3 种主色"
                else -> "跟着辅助线调整，再检查光线和水平"
            }
            else -> tips.firstOrNull() ?: "保持这个构图，按下快门"
        }
        val allTips = (listOf(secondary) + tips).distinct()
        return GuidanceResult(
            targetSide = side,
            targetX = TARGET_X_CENTER,
            targetY = 0.5f,
            primary = primary,
            secondary = secondary,
            allGood = allGood,
            statuses = statuses,
            face = null,
            sceneText = sceneText,
            sideMode = sideMode,
            levelOk = rollOk,
            rollDeg = ctx.rollDeg,
            shootingMode = shootingMode,
            angleMode = angleNow,
            shotScale = ShotScale.HALF,
            preset = preset,
            composition = CompositionMethod.THIRDS,
            guideSegments = guide,
            extraTargets = targets,
            tips = allTips,
            checklist = emptyList(),
            body = ctx.body,
            features = image,
            oblique = false
        )
    }

    // ---------------------------------------------------------------------
    // Composition helpers
    // ---------------------------------------------------------------------

    private fun suggestComposition(image: ImageFeatures, shot: ShotScale): CompositionMethod {
        if (!image.available) return CompositionMethod.THIRDS
        if (image.symmetry >= SYMMETRY_MIN && image.backgroundClutter > 0.03f) {
            return CompositionMethod.SYMMETRY
        }
        if (image.backgroundClutter > CLUTTER_MAX && image.lines.isNotEmpty()) {
            return CompositionMethod.FRAMING
        }
        val strongDiagonal = image.lines.any {
            val a = abs(it.angleDeg)
            (a in 20f..70f) && it.strength >= LEADING_STRENGTH
        }
        if (strongDiagonal && shot != ShotScale.CLOSE) {
            return CompositionMethod.LEADING
        }
        return CompositionMethod.THIRDS
    }

    private fun compositionShort(method: CompositionMethod): String = when (method) {
        CompositionMethod.AUTO -> "自动"
        CompositionMethod.THIRDS -> "三分"
        CompositionMethod.CENTER -> "居中"
        CompositionMethod.DIAGONAL -> "对角"
        CompositionMethod.LEADING -> "引导"
        CompositionMethod.FOREGROUND -> "前景"
        CompositionMethod.SYMMETRY -> "对称"
        CompositionMethod.FRAMING -> "框架"
        CompositionMethod.TRIANGLE -> "三角"
    }

    private fun compositionTip(method: CompositionMethod): String = when (method) {
        CompositionMethod.AUTO -> "跟着辅助线调整"
        CompositionMethod.THIRDS -> "三分：人物放左/右三分线，视线方向留空"
        CompositionMethod.CENTER -> "居中：把人物或眼神放在画面中轴"
        CompositionMethod.DIAGONAL -> "对角线：人物放对角线上，身体线条顺着斜线"
        CompositionMethod.LEADING -> "引导线：把人物放在线条延伸或汇聚的终点"
        CompositionMethod.FOREGROUND -> "前景：前景占下 1/5–1/4，别挡住人物脸"
        CompositionMethod.SYMMETRY -> "对称：人物放中轴，左右重量平衡"
        CompositionMethod.FRAMING -> "框架：用门、窗或树形成前景框，框住人物"
        CompositionMethod.TRIANGLE -> "三角形：头、肩、手形成三角，或用道具补三角"
    }

    private fun buildGuides(
        method: CompositionMethod,
        ctx: SceneContext,
        face: FaceGeometry,
        side: Side,
        targetX: Float,
        targetY: Float
    ): List<PhotoLine> {
        val list = mutableListOf<PhotoLine>()
        val image = ctx.image
        when (method) {
            CompositionMethod.CENTER, CompositionMethod.SYMMETRY ->
                list += PhotoLine(0.5f, 0f, 0.5f, 1f, 0.8f)

            CompositionMethod.DIAGONAL -> list += if (side == Side.RIGHT) {
                PhotoLine(0f, 1f, 1f, 0f, 0.9f)
            } else {
                PhotoLine(1f, 1f, 0f, 0f, 0.9f)
            }

            CompositionMethod.LEADING -> {
                if (image.lines.isNotEmpty()) {
                    list += image.lines.take(3).map { it.copy(strength = 0.9f) }
                } else {
                    list += PhotoLine(
                        if (side == Side.RIGHT) 0f else 1f, 1f,
                        targetX, targetY, 0.6f
                    )
                }
            }

            CompositionMethod.FOREGROUND -> list += PhotoLine(0f, 0.82f, 1f, 0.82f, 0.8f)

            CompositionMethod.FRAMING -> {
                val l = 0.12f
                val r = 0.88f
                val t = 0.14f
                val b = 0.86f
                list += PhotoLine(l, t, r, t, 0.75f)
                list += PhotoLine(r, t, r, b, 0.75f)
                list += PhotoLine(r, b, l, b, 0.75f)
                list += PhotoLine(l, b, l, t, 0.75f)
            }

            CompositionMethod.TRIANGLE -> {
                val shoulder = ctx.body?.avg(BodyPoint.LEFT_SHOULDER, BodyPoint.RIGHT_SHOULDER)
                val leftWrist = ctx.body?.get(BodyPoint.LEFT_WRIST)
                val rightWrist = ctx.body?.get(BodyPoint.RIGHT_WRIST)
                if (shoulder != null && leftWrist != null && rightWrist != null) {
                    list += PhotoLine(shoulder.x, shoulder.y, leftWrist.x, leftWrist.y, 0.85f)
                    list += PhotoLine(leftWrist.x, leftWrist.y, rightWrist.x, rightWrist.y, 0.85f)
                    list += PhotoLine(rightWrist.x, rightWrist.y, shoulder.x, shoulder.y, 0.85f)
                } else {
                    val top = (targetY - 0.12f).coerceAtLeast(0.05f)
                    val bottom = (targetY + 0.20f).coerceAtMost(0.95f)
                    val left = (targetX - 0.16f).coerceAtLeast(0.05f)
                    val right = (targetX + 0.16f).coerceAtMost(0.95f)
                    list += PhotoLine(targetX, top, right, bottom, 0.75f)
                    list += PhotoLine(right, bottom, left, bottom, 0.75f)
                    list += PhotoLine(left, bottom, targetX, top, 0.75f)
                }
            }

            CompositionMethod.THIRDS, CompositionMethod.AUTO -> Unit
        }
        return list
    }

    private fun addFeatureTips(
        ctx: SceneContext,
        face: FaceGeometry,
        shot: ShotScale,
        composition: CompositionMethod,
        tips: MutableList<String>
    ) {
        if (shootingMode != ShootingMode.PORTRAIT) return
        val image = ctx.image
        val hasNewData = image.available || ctx.body != null || composition != CompositionMethod.THIRDS
        if (!hasNewData) return

        if (image.available) {
            if (image.leftWeight > 0.62f) {
                tips += "右轻左重：往右加点元素，或把人物放空的那侧"
            } else if (image.leftWeight < 0.38f) {
                tips += "左轻右重：往左加点元素，或把人物放空的那侧"
            }
            if (image.topWeight > 0.62f && angleMode != AngleMode.LOW) {
                tips += "上方有元素：蹲低仰拍把它带进画面"
            } else if (image.topWeight < 0.38f && angleMode != AngleMode.HIGH) {
                tips += "背景偏低：俯拍更干净"
            }
            if (image.available && image.lines.isNotEmpty() && composition != CompositionMethod.LEADING) {
                tips += "引导线：让线条通向人物的位置"
            }
            if (image.available && image.symmetry >= SYMMETRY_MIN && image.backgroundClutter > 0.03f &&
                composition != CompositionMethod.SYMMETRY
            ) {
                tips += "有明显对称：试试把人放在中轴"
            }
        }
        if ((shot == ShotScale.FULL || shot == ShotScale.SEVEN) && ctx.body != null) {
            tips += "站姿：手机胸口高，距约 1 米，人物放中下两格"
            if (ctx.body.get(BodyPoint.LEFT_ANKLE) != null || ctx.body.get(BodyPoint.RIGHT_ANKLE) != null) {
                tips += "站姿侧身，用腿或建筑线条做对角线"
            }
        }
        if (ctx.body != null && ctx.body.get(BodyPoint.LEFT_WRIST) != null && ctx.body.get(BodyPoint.RIGHT_WRIST) != null) {
            tips += "手别抢戏：抬手约 45° 打破直线，或把手藏进口袋"
        }
        if (image.available && image.lines.isNotEmpty()) {
            tips += "直线干净、斜线动感、曲线温柔：先选一种线条"
        }
        if (shot == ShotScale.CLOSE) {
            tips += "高级：只拍局部留悬念，保留一个可识别点"
        }
        if (image.available) {
            tips += "六问：主体·光线·瞬间·视角·关联·减法（快门按三下原则）"
        }
        if (composition == CompositionMethod.THIRDS && shot == ShotScale.FULL) {
            tips += "远景：人物放四个三分交点之一，别放正中间"
        }
    }

    private fun singleIssueSecondary(
        issue: Issue,
        gazeNow: Side?,
        angleNow: AngleMode,
        shot: ShotScale
    ): String = when {
        issue.kind == IssueKind.LEVEL -> "想拍动感、冲击力时，可以刻意倾斜"
        issue.kind == IssueKind.POSITION && gazeNow != null -> "视线朝哪边，就给哪边留空间"
        issue.kind == IssueKind.ANGLE && angleNow == AngleMode.LOW -> "抬一点下巴，或侧一点脸"
        issue.kind == IssueKind.ANGLE && shot == ShotScale.FULL -> "把镜头抬平，或退回 1x 广角"
        issue.kind == IssueKind.ANGLE -> "把镜头抬平，或切到 2x"
        issue.kind == IssueKind.WIDE_EDGE -> "退回 1x，或离人物远一点"
        issue.kind == IssueKind.HEAD_OVERLAP -> "把人物移到线条之间的空白处"
        issue.kind == IssueKind.COLOR -> "一张照片不超过 2–3 种主色"
        issue.kind == IssueKind.BACKGROUND -> "背景做减法：靠近、换角度或用长焦"
        issue.kind == IssueKind.CLARITY -> "对焦在眼睛上，稳住再按快门"
        issue.kind == IssueKind.EYE_LINE -> "特写：眼睛落在上三分线附近"
        issue.kind == IssueKind.LEADING -> "找一条栏杆、道路或光影线，人物站在延伸方向"
        issue.kind == IssueKind.CROP -> "切在关节之间：别切手腕、膝盖、脚踝"
        else -> "跟着标记和箭头调整"
    }

    // ---------------------------------------------------------------------
    // Body / shot scale / crops
    // ---------------------------------------------------------------------

    private fun shotScaleFor(faceH: Float, body: BodyGeometry?): ShotScale {
        if (body != null) {
            val ankle = body.avg(BodyPoint.LEFT_ANKLE, BodyPoint.RIGHT_ANKLE)
            val knee = body.avg(BodyPoint.LEFT_KNEE, BodyPoint.RIGHT_KNEE)
            val hip = body.avg(BodyPoint.LEFT_HIP, BodyPoint.RIGHT_HIP)
            val shoulder = body.avg(BodyPoint.LEFT_SHOULDER, BodyPoint.RIGHT_SHOULDER)
            if (ankle != null && ankle.y <= 1.05f) return ShotScale.FULL
            if (knee != null && knee.y <= 1.05f) return ShotScale.SEVEN
            if (hip != null && hip.y <= 1.05f) return ShotScale.HALF
            if (shoulder != null && shoulder.y <= 1.02f) {
                return if (faceH >= 0.34f) ShotScale.MEDIUM else ShotScale.HALF
            }
        }
        return when {
            faceH < FACE_MIN_H -> ShotScale.FULL
            faceH < HALF_MAX_H -> ShotScale.HALF
            else -> ShotScale.CLOSE
        }
    }

    /** crop rules: crop_closeup / crop_medium / crop_half / crop_seven / crop_full. */
    private fun cropIssuesFor(body: BodyGeometry, face: FaceGeometry, shot: ShotScale): List<Issue> {
        val out = mutableListOf<Issue>()
        val shoulder = body.avg(BodyPoint.LEFT_SHOULDER, BodyPoint.RIGHT_SHOULDER)
        val hip = body.avg(BodyPoint.LEFT_HIP, BodyPoint.RIGHT_HIP)
        val knee = body.avg(BodyPoint.LEFT_KNEE, BodyPoint.RIGHT_KNEE)
        val ankle = body.avg(BodyPoint.LEFT_ANKLE, BodyPoint.RIGHT_ANKLE)
        val nose = body.get(BodyPoint.NOSE)
        val leftWrist = body.get(BodyPoint.LEFT_WRIST)
        val rightWrist = body.get(BodyPoint.RIGHT_WRIST)
        val lowestWrist = listOfNotNull(leftWrist, rightWrist).maxByOrNull { it.y }

        // 全身：脚下留白；顶天立地由既有 headroom 规则处理。
        if (ankle != null && ankle.y in 0.90f..1.06f && (shot == ShotScale.FULL || shot == ShotScale.SEVEN)) {
            out += Issue(IssueKind.CROP, "全身：脚下留空间，别顶天立地")
        }
        // 七分：切在小腿，别切膝盖。
        if (knee != null && ankle == null && knee.y in 0.86f..1.06f) {
            out += Issue(IssueKind.CROP, "七分切在小腿，别切膝盖：机位上下移一点")
        }
        // 半身：别切手腕；允许切在臀部/大腿。
        if (lowestWrist != null && lowestWrist.y in 0.86f..1.06f &&
            shoulder != null && shoulder.y < 0.92f
        ) {
            out += Issue(IssueKind.CROP, "别切手腕：半身往下带到臀部/大腿")
        }
        // 特写：别切脖子，切在锁骨/肩以上。
        if (shoulder != null && nose != null) {
            val neckY = shoulder.y - 0.04f
            if (neckY in 0.90f..1.04f && face.h >= 0.32f) {
                out += Issue(IssueKind.CROP, "特写别切脖子：下移到锁骨/肩")
            }
        }
        // 近景：切在胸部，别切腰。
        if (shoulder != null && hip != null) {
            val waist = shoulder.y + 0.62f * (hip.y - shoulder.y)
            if (waist in 0.90f..1.04f && face.h >= FACE_MIN_H && face.h < 0.34f && shot != ShotScale.FULL) {
                out += Issue(IssueKind.CROP, "近景切在胸部，别切腰")
            }
        }
        return out.distinctBy { it.text }.take(2)
    }

    private fun classifyAngle(pitch: Float): AngleMode {
        val next = when (angleMode) {
            AngleMode.LOW -> when {
                pitch > ANGLE_OFF_DEG -> AngleMode.LOW
                pitch < -ANGLE_ON_DEG -> AngleMode.HIGH
                else -> AngleMode.EYE
            }
            AngleMode.HIGH -> when {
                pitch < -ANGLE_OFF_DEG -> AngleMode.HIGH
                pitch > ANGLE_ON_DEG -> AngleMode.LOW
                else -> AngleMode.EYE
            }
            AngleMode.EYE -> when {
                pitch >= ANGLE_ON_DEG -> AngleMode.LOW
                pitch <= -ANGLE_ON_DEG -> AngleMode.HIGH
                else -> AngleMode.EYE
            }
        }
        angleMode = next
        return next
    }

    private fun needsHighAngleAdjust(angle: AngleMode, shot: ShotScale, zoom: Float): Boolean {
        if (angle != AngleMode.HIGH) return false
        return when (shot) {
            ShotScale.HALF, ShotScale.SEVEN -> zoom < HALF_TELE_ZOOM
            ShotScale.FULL -> zoom > HIGH_FULL_MAX_ZOOM
            ShotScale.CLOSE, ShotScale.MEDIUM -> false
        }
    }

    private fun targetYFor(mode: ShootingMode, composition: CompositionMethod, shot: ShotScale, face: FaceGeometry): Float {
        if (mode != ShootingMode.PORTRAIT) return TARGET_Y_CHECKIN
        if (composition == CompositionMethod.CENTER || composition == CompositionMethod.SYMMETRY) {
            return CENTER_TARGET_Y
        }
        if (composition == CompositionMethod.THIRDS && shot == ShotScale.HALF) {
            val eye = face.eyeLineY ?: (face.cy - face.h * 0.06f)
            return (THIRD + (face.cy - eye)).coerceIn(0.20f, 0.55f)
        }
        return TARGET_Y
    }

    private fun targetYForMode(): Float =
        if (shootingMode == ShootingMode.PORTRAIT) TARGET_Y else TARGET_Y_CHECKIN

    private fun noFaceTargetX(): Float =
        if (shootingMode == ShootingMode.CHECKIN_ATMOSPHERE) TARGET_X_CENTER else targetXFor(side)

    private fun targetXFor(s: Side): Float = if (s == Side.LEFT) THIRD else 2f * THIRD

    private fun noFaceHint(): String = when (shootingMode) {
        ShootingMode.PORTRAIT -> "对准人物，我会实时告诉你站在哪"
        ShootingMode.CHECKIN_LANDMARK -> "先找地标，再把人物放进另一侧下方"
        ShootingMode.CHECKIN_ATMOSPHERE -> "把人物放在画面中间偏下"
        else -> "跟着辅助线调整"
    }

    private fun allGoodText(): String = when (shootingMode) {
        ShootingMode.PORTRAIT -> "构图不错，可以拍"
        ShootingMode.CHECKIN_LANDMARK -> "打卡构图不错，可以拍"
        ShootingMode.CHECKIN_ATMOSPHERE -> "氛围构图不错，可以拍"
        else -> "构图不错，可以拍"
    }

    private fun allGoodHint(): String = when (shootingMode) {
        ShootingMode.PORTRAIT -> "保持这个位置，按下快门"
        ShootingMode.CHECKIN_LANDMARK -> "地标在另一侧上方，人物在这一侧下方"
        ShootingMode.CHECKIN_ATMOSPHERE -> "氛围在上半，人物在中间偏下"
        else -> "保持这个构图，按下快门"
    }

    private fun distanceIssueText(tooFar: Boolean): String {
        if (tooFar) {
            return if (shootingMode == ShootingMode.PORTRAIT) "靠近一点，让人物更大"
            else "靠近一点，让人物更明显"
        }
        return when (shootingMode) {
            ShootingMode.PORTRAIT -> "退后一点，别太近"
            ShootingMode.CHECKIN_LANDMARK -> "退后一点，把地标带进画面"
            ShootingMode.CHECKIN_ATMOSPHERE -> "退后一点，多留点环境"
            else -> "退后一点，别太近"
        }
    }

    private fun positionText(dx: Float, dy: Float): String {
        val horizontal = if (abs(dx) > POS_TOL_X) {
            if (dx > 0f) "右" else "左"
        } else ""
        // dy = targetY - cy, so a negative dy means the face is too low and
        // needs to move up in the frame.
        val vertical = if (abs(dy) > POS_TOL_Y) {
            if (dy < 0f) "上" else "下"
        } else ""
        val dir = horizontal + vertical
        return if (dir.isEmpty()) "人物位置很好" else "人物再往${dir}一点"
    }

    private fun levelText(roll: Float): String {
        val deg = abs(roll).roundToInt().coerceAtLeast(1)
        // Positive roll = phone's right side is down (tilted clockwise).
        return if (roll > 0f) "手机向左转 ${deg}°" else "手机向右转 ${deg}°"
    }

    private fun settlePrimary(candidate: String, nowMs: Long): String {
        val current = currentPrimary
        if (current == null) {
            currentPrimary = candidate
            pendingPrimary = null
            return candidate
        }
        if (candidate == current) {
            pendingPrimary = null
            return current
        }
        if (pendingPrimary != candidate) {
            pendingPrimary = candidate
            pendingSince = nowMs
            return current
        }
        if (nowMs - pendingSince >= TEXT_HOLD_MS) {
            currentPrimary = candidate
            pendingPrimary = null
            return candidate
        }
        return current
    }

    private fun sceneLabel(hasFace: Boolean, labels: List<String>): String {
        val sceneName = when (shootingMode) {
            ShootingMode.LANDSCAPE -> "风光"
            ShootingMode.FOOD -> "美食"
            ShootingMode.ARCHITECTURE -> "建筑"
            ShootingMode.NIGHT -> "夜景"
            ShootingMode.STREET -> "街拍"
            else -> null
        }
        if (sceneName != null) return sceneName
        val mapped = labels.asSequence().mapNotNull { mapLabel(it) }.toList()
        val personLabel = mapped.any { it == "人像" }
        val nonPerson = mapped.firstOrNull { it != "人像" }
        return when {
            hasFace && nonPerson != null -> "人像 · $nonPerson"
            hasFace -> "人像"
            personLabel -> "人像 · 寻找人物"
            nonPerson != null -> "$nonPerson · 寻找人物"
            else -> "寻找人物"
        }
    }

    private fun mapLabel(raw: String): String? {
        val t = raw.lowercase()
        return when {
            t.contains("food") || t.contains("dish") || t.contains("cuisine") ||
                t.contains("meal") || t.contains("dessert") || t.contains("fruit") ||
                t.contains("drink") || t.contains("beverage") -> "美食"

            t.contains("building") || t.contains("architecture") || t.contains("house") ||
                t.contains("skyscraper") || t.contains("bridge") || t.contains("city") ||
                t.contains("tower") -> "建筑"

            t.contains("night") || t.contains("moon") || t.contains("dark") ||
                t.contains("evening") -> "夜景"

            t.contains("street") || t.contains("road") || t.contains("vehicle") ||
                t.contains("car") || t.contains("traffic") -> "街拍"

            t.contains("sky") || t.contains("cloud") || t.contains("nature") ||
                t.contains("mountain") || t.contains("beach") || t.contains("lake") ||
                t.contains("river") || t.contains("forest") || t.contains("tree") ||
                t.contains("flower") || t.contains("grass") || t.contains("garden") ||
                t.contains("park") || t.contains("sunset") || t.contains("sunrise") ||
                t.contains("sea") || t.contains("ocean") || t.contains("landscape") ||
                t.contains("outdoor") -> "风景"

            t.contains("person") || t.contains("portrait") || t.contains("face") ||
                t.contains("selfie") || t.contains("smile") || t.contains("human") -> "人像"

            else -> null
        }
    }

    private fun lerp(from: Float, to: Float, alpha: Float): Float = from + (to - from) * alpha
}
