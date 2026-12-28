package com.kphoto.coach.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidanceEngineTest {

    private val third = 1f / 3f
    private val rightX = 2f / 3f

    private fun face(
        cx: Float = rightX,
        cy: Float = 0.33f,
        w: Float = 0.2f,
        h: Float = 0.3f,
        yaw: Float = 0f
    ) = FaceGeometry(cx = cx, cy = cy, w = w, h = h, yaw = yaw)

    private fun ctx(
        roll: Float = 0f,
        brightness: Float = 0.5f,
        faceLuma: Float? = 0.5f,
        labels: List<String> = emptyList(),
        pitch: Float = 0f,
        zoom: Float = 1f
    ) = SceneContext(
        rollDeg = roll,
        brightness = brightness,
        faceLuma = faceLuma,
        labels = labels,
        pitchDeg = pitch,
        zoomRatio = zoom
    )

    @Test
    fun allGoodAtRightThird() {
        val engine = GuidanceEngine()
        val result = engine.update(face(), ctx(), 1000L)
        assertTrue(result.allGood)
        assertEquals("构图不错，可以拍", result.primary)
        assertEquals(rightX, result.targetX, 0.0001f)
        assertTrue(result.statuses.all { it.ok })
    }

    @Test
    fun noFaceAsksToAimAtSubject() {
        val engine = GuidanceEngine()
        val result = engine.update(null, ctx(), 1000L)
        assertFalse(result.allGood)
        assertEquals("把人物放进画面", result.primary)
        assertEquals("未检测到", result.statuses.first { it.label == "位置" }.detail)
    }

    @Test
    fun farFaceAsksToComeCloser() {
        val engine = GuidanceEngine()
        val result = engine.update(face(h = 0.1f), ctx(), 1000L)
        assertFalse(result.allGood)
        assertTrue(result.primary.contains("靠近"))
        assertEquals("太远", result.statuses.first { it.label == "距离" }.detail)
    }

    @Test
    fun closeFaceAsksToStepBack() {
        val engine = GuidanceEngine()
        val result = engine.update(face(h = 0.6f), ctx(), 1000L)
        assertTrue(result.primary.contains("退后"))
        assertEquals("太近", result.statuses.first { it.label == "距离" }.detail)
    }

    @Test
    fun positionMovesLeftWhenFaceIsTooFarRight() {
        val engine = GuidanceEngine()
        // Face sits right of the right-third target: must move left.
        val result = engine.update(face(cx = 0.9f, cy = 0.33f), ctx(), 1000L)
        assertEquals("人物再往左一点", result.primary)
        val pos = result.statuses.first { it.label == "位置" }
        assertFalse(pos.ok)
        assertEquals("偏右", pos.detail)
    }

    @Test
    fun positionMovesUpWhenFaceIsTooLow() {
        val engine = GuidanceEngine()
        // Face is inside tolerance on x but too low: must move up.
        val result = engine.update(face(cx = rightX, cy = 0.45f), ctx(), 1000L)
        assertEquals("人物再往上一点", result.primary)
        val pos = result.statuses.first { it.label == "位置" }
        assertFalse(pos.ok)
        assertEquals("偏低", pos.detail)
    }

    @Test
    fun tooMuchHeadroomAsksToLowerCamera() {
        val engine = GuidanceEngine()
        // h=0.18 and cy=0.39 keeps size and vertical position valid while
        // leaving 30% headroom (over the 25% limit).
        val result = engine.update(face(h = 0.18f, cy = 0.39f), ctx(), 1000L)
        assertTrue(result.primary.contains("头顶留白太多"))
        val headroom = result.statuses.first { it.label == "留白" }
        assertFalse(headroom.ok)
        assertEquals("偏多", headroom.detail)
    }

    @Test
    fun tightHeadroomAsksToRaiseCamera() {
        val engine = GuidanceEngine()
        // h=0.46 and cy=0.265: position and size are valid, headroom is ~3.5%.
        val result = engine.update(face(h = 0.46f, cy = 0.265f), ctx(), 1000L)
        assertTrue(result.primary.contains("头顶太挤"))
        val headroom = result.statuses.first { it.label == "留白" }
        assertFalse(headroom.ok)
        assertEquals("偏少", headroom.detail)
    }

    @Test
    fun rollDirectionText() {
        val clockwise = GuidanceEngine()
        val r1 = clockwise.update(face(), ctx(roll = 5.0f), 1000L)
        assertTrue(r1.primary.contains("手机向左转 5"))
        assertFalse(r1.levelOk)

        val counter = GuidanceEngine()
        val r2 = counter.update(face(), ctx(roll = -5.0f), 1000L)
        assertTrue(r2.primary.contains("手机向右转 5"))
        assertFalse(r2.levelOk)
    }

    @Test
    fun backlitAsksToTurnTowardLight() {
        val engine = GuidanceEngine()
        val result = engine.update(face(), ctx(brightness = 0.5f, faceLuma = 0.3f), 1000L)
        assertTrue(result.primary.contains("逆光"))
        assertTrue(result.secondary.isNotEmpty())
    }

    @Test
    fun autoSideFollowsFaceAcrossCenter() {
        val engine = GuidanceEngine()
        val left = engine.update(face(cx = 0.25f), ctx(), 1000L)
        assertEquals(Side.LEFT, left.targetSide)
        assertEquals(third, left.targetX, 0.0001f)

        var result = left
        for (i in 0 until 8) {
            result = engine.update(face(cx = 0.85f), ctx(), 2000L + i * 100L)
        }
        assertEquals(Side.RIGHT, result.targetSide)
        assertEquals(rightX, result.targetX, 0.0001f)
    }

    @Test
    fun manualSideModeOverridesAuto() {
        val engine = GuidanceEngine()
        assertEquals(SideMode.LEFT, engine.cycleSideMode())
        val left = engine.update(face(cx = 0.8f), ctx(), 1000L)
        assertEquals(Side.LEFT, left.targetSide)
        assertEquals(third, left.targetX, 0.0001f)

        assertEquals(SideMode.RIGHT, engine.cycleSideMode())
        val right = engine.update(face(cx = 0.2f), ctx(), 2000L)
        assertEquals(Side.RIGHT, right.targetSide)
        assertEquals(rightX, right.targetX, 0.0001f)

        assertEquals(SideMode.AUTO, engine.cycleSideMode())
    }

    @Test
    fun primaryTextDebouncesBeforeChanging() {
        val engine = GuidanceEngine()
        val first = engine.update(face(), ctx(), 1000L)
        assertEquals("构图不错，可以拍", first.primary)

        // Candidate changes immediately, but the displayed line holds for 300ms.
        val pending = engine.update(face(cx = 0.9f), ctx(), 1100L)
        assertEquals("构图不错，可以拍", pending.primary)

        val settled = engine.update(face(cx = 0.9f), ctx(), 1500L)
        assertTrue(settled.primary.contains("往左"))
    }

    @Test
    fun sceneLabelsAreFriendlyChinese() {
        val engine = GuidanceEngine()
        val withFace = engine.update(
            face(),
            ctx(labels = listOf("Building", "Sky", "Outdoor")),
            1000L
        )
        assertEquals("人像 · 建筑", withFace.sceneText)

        val noFace = engine.update(null, ctx(labels = listOf("Food")), 2000L)
        assertEquals("美食 · 寻找人物", noFace.sceneText)

        val nothing = engine.update(null, ctx(labels = emptyList()), 3000L)
        assertEquals("寻找人物", nothing.sceneText)
    }

    @Test
    fun gazeRightMovesTargetToLeftThird() {
        val engine = GuidanceEngine()
        val result = engine.update(
            face(cx = 0.5f, cy = 0.33f, yaw = 20f),
            ctx(),
            1000L
        )
        assertEquals(Side.LEFT, result.targetSide)
        assertEquals(third, result.targetX, 0.0001f)
        assertTrue(result.primary.contains("往左"))
        assertEquals("视线朝哪边，就给哪边留空间", result.secondary)
        assertTrue(result.statuses.first { it.label == "视线" }.ok)
    }

    @Test
    fun gazeLeftWithSubjectOnRightThirdIsAllGood() {
        val engine = GuidanceEngine()
        val result = engine.update(
            face(cx = rightX, cy = 0.33f, yaw = -20f),
            ctx(),
            1000L
        )
        assertEquals(Side.RIGHT, result.targetSide)
        assertTrue(result.allGood)
        assertEquals("构图不错，可以拍", result.primary)
        assertTrue(result.statuses.first { it.label == "视线" }.ok)
    }

    @Test
    fun manualSideWarnsWhenGazePointsOutward() {
        val engine = GuidanceEngine()
        assertEquals(SideMode.LEFT, engine.cycleSideMode())
        val result = engine.update(
            face(cx = third, cy = 0.33f, yaw = -20f),
            ctx(),
            1000L
        )
        assertEquals(Side.LEFT, result.targetSide)
        assertFalse(result.allGood)
        assertEquals("视线没留白，换一侧或看向内侧", result.primary)
        val gaze = result.statuses.first { it.label == "视线" }
        assertFalse(gaze.ok)
        assertEquals("没留", gaze.detail)
    }

    @Test
    fun levelOnlyIssueMentionsDeliberateTilt() {
        val engine = GuidanceEngine()
        val result = engine.update(face(), ctx(roll = 5f), 1000L)
        assertTrue(result.primary.contains("手机向左转 5"))
        assertEquals("想拍动感、冲击力时，可以刻意倾斜", result.secondary)
        assertFalse(result.levelOk)
    }

    @Test
    fun checkinModesUseTheirTargets() {
        val engine = GuidanceEngine()
        assertEquals(ShootingMode.CHECKIN_LANDMARK, engine.cycleShootingMode())
        val landmark = engine.update(
            face(cx = rightX, cy = 0.56f, h = 0.16f, yaw = 30f),
            ctx(labels = listOf("Building")),
            1000L
        )
        assertEquals(ShootingMode.CHECKIN_LANDMARK, landmark.shootingMode)
        assertEquals(Side.RIGHT, landmark.targetSide)
        assertEquals(rightX, landmark.targetX, 0.0001f)
        assertEquals(GuidanceEngine.TARGET_Y_CHECKIN, landmark.targetY, 0.0001f)
        assertTrue(landmark.allGood)
        assertEquals(listOf("位置", "距离", "水平"), landmark.statuses.map { it.label })

        assertEquals(ShootingMode.CHECKIN_ATMOSPHERE, engine.cycleShootingMode())
        val atmosphere = engine.update(
            face(cx = 0.5f, cy = 0.56f, h = 0.16f, yaw = 0f),
            ctx(),
            2000L
        )
        assertEquals(ShootingMode.CHECKIN_ATMOSPHERE, atmosphere.shootingMode)
        assertEquals(0.5f, atmosphere.targetX, 0.0001f)
        assertEquals(GuidanceEngine.TARGET_Y_CHECKIN, atmosphere.targetY, 0.0001f)
        assertTrue(atmosphere.allGood)

        assertEquals(ShootingMode.PORTRAIT, engine.cycleShootingMode())
    }

    @Test
    fun eyeLevelHalfBodySuggestsPosingAnd2x() {
        val engine = GuidanceEngine()
        val result = engine.update(face(h = 0.25f), ctx(), 1000L)
        assertTrue(result.allGood)
        assertEquals(AngleMode.EYE, result.angleMode)
        assertEquals(ShotScale.HALF, result.shotScale)
        assertEquals("平拍摆点动作 · 半身用 2x", result.secondary)
        assertTrue(result.statuses.none { it.label == "机位" })
    }

    @Test
    fun lowAngleFrontalWarnsDoubleChin() {
        val engine = GuidanceEngine()
        val result = engine.update(face(h = 0.25f), ctx(pitch = 20f), 1000L)
        assertFalse(result.allGood)
        assertEquals(AngleMode.LOW, result.angleMode)
        assertEquals("低机位正脸易双下巴：侧脸或抬下巴", result.primary)
        assertEquals("抬一点下巴，或侧一点脸", result.secondary)
        val angle = result.statuses.first { it.label == "机位" }
        assertFalse(angle.ok)
        assertEquals("仰拍", angle.detail)
    }

    @Test
    fun lowAngleSideFacePasses() {
        val engine = GuidanceEngine()
        val result = engine.update(
            face(cx = third, h = 0.25f, yaw = 25f),
            ctx(pitch = 20f),
            1000L
        )
        assertTrue(result.allGood)
        assertEquals(AngleMode.LOW, result.angleMode)
        assertEquals("低机位保持侧脸抬下巴 · 半身用 2x", result.secondary)
        val angle = result.statuses.first { it.label == "机位" }
        assertTrue(angle.ok)
        assertEquals("仰拍", angle.detail)
    }

    @Test
    fun highAngleHalfBodyAsksFor2xThenPasses() {
        val engine = GuidanceEngine()
        val warned = engine.update(face(h = 0.25f), ctx(pitch = -20f), 1000L)
        assertFalse(warned.allGood)
        assertEquals(AngleMode.HIGH, warned.angleMode)
        assertEquals("高机位半身：切 2x 防头大", warned.primary)
        assertEquals("把镜头抬平，或切到 2x", warned.secondary)
        assertFalse(warned.statuses.first { it.label == "机位" }.ok)

        val other = GuidanceEngine()
        val passed = other.update(face(h = 0.25f), ctx(pitch = -20f, zoom = 2f), 1000L)
        assertTrue(passed.allGood)
        assertEquals(AngleMode.HIGH, passed.angleMode)
        assertEquals("高机位半身用长焦", passed.secondary)
        val angle = passed.statuses.first { it.label == "机位" }
        assertTrue(angle.ok)
        assertEquals("俯拍", angle.detail)
    }

    @Test
    fun wideAngleNearEdgeWarnsAndAwayFromEdgePasses() {
        val engine = GuidanceEngine()
        val near = engine.update(face(cx = 0.9f, h = 0.25f), ctx(zoom = 0.6f), 1000L)
        assertFalse(near.allGood)
        assertEquals("广角别把人头放边缘，退回 1x 或拉远", near.secondary)
        val nearChip = near.statuses.first { it.label == "焦段" }
        assertFalse(nearChip.ok)
        assertEquals("广角", nearChip.detail)

        val other = GuidanceEngine()
        val away = other.update(face(h = 0.25f), ctx(zoom = 0.6f), 1000L)
        assertTrue(away.allGood)
        assertEquals("平拍摆点动作 · 半身用 2x", away.secondary)
        val awayChip = away.statuses.first { it.label == "焦段" }
        assertTrue(awayChip.ok)
    }

    // ------------------------------------------------------------------
    // v1.0: presets, scene modes, oblique, pose/crop and image-feature rules
    // ------------------------------------------------------------------

    private fun feat(
        clarity: Float = 1f,
        clutter: Float = 0f,
        colors: Int = 3,
        symmetry: Float = 0f,
        horizon: Float? = null,
        lines: List<PhotoLine> = emptyList(),
        left: Float = 0.5f,
        top: Float = 0.5f
    ) = ImageFeatures(
        available = true,
        clarity = clarity,
        backgroundClutter = clutter,
        dominantColors = colors,
        leftWeight = left,
        topWeight = top,
        symmetry = symmetry,
        horizonY = horizon,
        lines = lines,
        meanLuma = 0.5f
    )

    private fun richCtx(
        image: ImageFeatures = ImageFeatures(),
        body: BodyGeometry? = null,
        roll: Float = 0f,
        pitch: Float = 0f,
        zoom: Float = 1f
    ) = SceneContext(
        rollDeg = roll,
        brightness = 0.5f,
        faceLuma = 0.5f,
        labels = emptyList(),
        pitchDeg = pitch,
        zoomRatio = zoom,
        body = body,
        image = image
    )

    private fun body(vararg pairs: Pair<BodyPoint, PhotoPoint>) =
        BodyGeometry(mapOf(*pairs))

    @Test
    fun presetCenterTargetsCenterAxis() {
        val engine = GuidanceEngine()
        engine.selectPreset(CoachPreset.PORTRAIT_CENTER)
        val r = engine.update(face(cx = 0.5f, cy = 0.38f, h = 0.29f), richCtx(), 1000L)
        assertTrue(r.allGood)
        assertEquals(0.5f, r.targetX, 0.0001f)
        assertEquals(0.38f, r.targetY, 0.0001f)
        assertEquals(CoachPreset.PORTRAIT_CENTER, r.preset)
        assertEquals(CompositionMethod.CENTER, r.composition)
        assertEquals("居中", r.statuses.first { it.label == "构图" }.detail)
        assertTrue(r.guideSegments.any { kotlin.math.abs(it.x1 - 0.5f) < 0.001f && kotlin.math.abs(it.x2 - 0.5f) < 0.001f })
    }

    @Test
    fun cyclePresetVisitsAllPresetsAndSelectPresetChangesMode() {
        val engine = GuidanceEngine()
        assertEquals(CoachPreset.AUTO, engine.preset)
        val count = CoachPreset.values().size
        for (i in 0 until count) engine.cyclePreset()
        assertEquals(CoachPreset.AUTO, engine.preset)
        engine.cyclePreset()
        assertEquals(CoachPreset.PORTRAIT_THIRDS, engine.preset)
        engine.selectPreset(CoachPreset.FOOD)
        assertEquals(CoachPreset.FOOD, engine.preset)
        assertEquals(ShootingMode.FOOD, engine.shootingMode)
    }

    @Test
    fun landscapeModeEvaluatesHorizonWithoutFace() {
        val engine = GuidanceEngine()
        engine.selectPreset(CoachPreset.LANDSCAPE)
        val good = engine.update(null, richCtx(image = feat(horizon = third)), 1000L)
        assertTrue(good.allGood)
        assertEquals("风光构图不错，可以拍", good.primary)
        assertEquals(ShootingMode.LANDSCAPE, good.shootingMode)
        assertEquals(null, good.face)
        assertTrue(good.statuses.first { it.label == "构图" }.ok)
        assertTrue(good.guideSegments.size >= 3)

        val other = GuidanceEngine()
        other.selectPreset(CoachPreset.LANDSCAPE)
        val off = other.update(null, richCtx(image = feat(horizon = 0.5f)), 1000L)
        assertFalse(off.allGood)
        assertTrue(off.primary.contains("地平线"))
        assertFalse(off.statuses.first { it.label == "构图" }.ok)
    }

    @Test
    fun foodArchitectureNightStreetModes() {
        val food = GuidanceEngine()
        food.selectPreset(CoachPreset.FOOD)
        val tooMany = food.update(null, richCtx(image = feat(colors = 5)), 1000L)
        assertFalse(tooMany.allGood)
        assertEquals("颜色太多：让主题只留 2–3 种主色", tooMany.primary)
        assertEquals("颜色多", tooMany.statuses.first { it.label == "构图" }.detail)
        val foodOk = GuidanceEngine().apply { selectPreset(CoachPreset.FOOD) }
            .update(null, richCtx(image = feat(colors = 3)), 1000L)
        assertTrue(foodOk.allGood)
        assertEquals("美食构图不错，可以拍", foodOk.primary)

        val arch = GuidanceEngine()
        arch.selectPreset(CoachPreset.ARCHITECTURE)
        val sym = arch.update(null, richCtx(image = feat(symmetry = 0.9f)), 1000L)
        assertTrue(sym.allGood)
        assertEquals("建筑对称：把中轴放中间", sym.primary)

        val night = GuidanceEngine()
        night.selectPreset(CoachPreset.NIGHT)
        val n = night.update(null, richCtx(), 1000L)
        assertTrue(n.allGood)
        assertEquals("夜景：找灯光做点/线，稳住手机", n.primary)

        val street = GuidanceEngine()
        street.selectPreset(CoachPreset.STREET)
        val s = street.update(null, richCtx(), 1000L)
        assertTrue(s.allGood)
        assertEquals("街拍：先构好图，等人物走进画面", s.primary)
    }

    @Test
    fun obliquePresetRequiresTiltAndLowerLeftThird() {
        val engine = GuidanceEngine()
        engine.selectPreset(CoachPreset.OBLIQUE)
        val good = engine.update(face(cx = third, cy = 2f * third, h = 0.29f), richCtx(roll = 32f), 1000L)
        assertTrue(good.allGood)
        assertEquals("斜构图不错，可以拍", good.primary)
        assertTrue(good.oblique)
        assertEquals(third, good.targetX, 0.0001f)
        assertEquals(2f * third, good.targetY, 0.0001f)
        assertTrue(good.guideSegments.any { it.x1 == 1f && it.y1 == 0f && it.x2 == 0f && it.y2 == 1f })
        assertTrue(good.statuses.first { it.label == "斜拍" }.ok)

        val other = GuidanceEngine()
        other.selectPreset(CoachPreset.OBLIQUE)
        val bad = other.update(face(cx = third, cy = 2f * third, h = 0.29f), richCtx(roll = 5f), 1000L)
        assertFalse(bad.allGood)
        assertEquals("斜构图：把手机倾斜 20–45°", bad.primary)
        assertEquals("0°", bad.statuses.first { it.label == "斜拍" }.detail)
        assertFalse(bad.statuses.first { it.label == "斜拍" }.ok)
    }

    @Test
    fun autoCompositionSuggestsSymmetryLeadingAndFraming() {
        val sym = GuidanceEngine()
        val r1 = sym.update(face(cx = 0.5f, cy = 0.38f, h = 0.29f), richCtx(image = feat(symmetry = 0.9f, clutter = 0.05f)), 1000L)
        assertEquals(CompositionMethod.SYMMETRY, r1.composition)
        assertEquals("对称", r1.statuses.first { it.label == "构图" }.detail)
        assertTrue(r1.allGood)

        val leading = GuidanceEngine()
        val r2 = leading.update(
            face(cx = rightX, cy = 0.33f, h = 0.29f),
            richCtx(image = feat(lines = listOf(PhotoLine(0f, 0.98f, 1f, 0.45f, 0.8f)))),
            1000L
        )
        assertEquals(CompositionMethod.LEADING, r2.composition)
        assertEquals("引导", r2.statuses.first { it.label == "构图" }.detail)
        assertTrue(r2.guideSegments.isNotEmpty())
        assertTrue(r2.allGood)

        val framing = GuidanceEngine()
        val r3 = framing.update(
            face(cx = rightX, cy = 0.33f, h = 0.29f),
            richCtx(image = feat(clutter = 0.3f, lines = listOf(PhotoLine(0f, 0.2f, 1f, 0.6f, 0.8f)))),
            1000L
        )
        assertEquals(CompositionMethod.FRAMING, r3.composition)
        assertEquals("框架", r3.statuses.first { it.label == "构图" }.detail)
        assertEquals(4, r3.guideSegments.size)
        assertFalse(r3.allGood)
        assertFalse(r3.statuses.first { it.label == "背景" }.ok)
    }

    @Test
    fun cropRulesFullWristAndNeck() {
        val fullBody = body(
            BodyPoint.LEFT_SHOULDER to PhotoPoint(0.4f, 0.25f),
            BodyPoint.RIGHT_SHOULDER to PhotoPoint(0.6f, 0.25f),
            BodyPoint.LEFT_HIP to PhotoPoint(0.42f, 0.5f),
            BodyPoint.RIGHT_HIP to PhotoPoint(0.58f, 0.5f),
            BodyPoint.LEFT_KNEE to PhotoPoint(0.42f, 0.75f),
            BodyPoint.RIGHT_KNEE to PhotoPoint(0.58f, 0.75f),
            BodyPoint.LEFT_ANKLE to PhotoPoint(0.42f, 0.95f),
            BodyPoint.RIGHT_ANKLE to PhotoPoint(0.58f, 0.95f)
        )
        val full = GuidanceEngine().update(face(h = 0.1f), richCtx(body = fullBody), 1000L)
        assertEquals(ShotScale.FULL, full.shotScale)
        assertTrue(full.secondary.contains("脚下留空间"))
        assertFalse(full.allGood)

        val wristBody = body(
            BodyPoint.LEFT_SHOULDER to PhotoPoint(0.4f, 0.35f),
            BodyPoint.RIGHT_SHOULDER to PhotoPoint(0.6f, 0.35f),
            BodyPoint.LEFT_WRIST to PhotoPoint(0.35f, 0.93f)
        )
        val wrist = GuidanceEngine().update(face(h = 0.3f), richCtx(body = wristBody), 1000L)
        assertEquals(ShotScale.HALF, wrist.shotScale)
        assertTrue(wrist.primary.contains("别切手腕"))
        assertEquals("切在关节之间：别切手腕、膝盖、脚踝", wrist.secondary)

        val neckBody = body(
            BodyPoint.LEFT_SHOULDER to PhotoPoint(0.4f, 0.95f),
            BodyPoint.RIGHT_SHOULDER to PhotoPoint(0.6f, 0.95f),
            BodyPoint.NOSE to PhotoPoint(0.5f, 0.3f)
        )
        val neck = GuidanceEngine().update(
            FaceGeometry(cx = rightX, cy = 0.33f, w = 0.2f, h = 0.36f),
            richCtx(body = neckBody),
            1000L
        )
        assertEquals(ShotScale.MEDIUM, neck.shotScale)
        assertTrue(neck.primary.contains("特写别切脖子"))
        assertFalse(neck.allGood)
    }

    @Test
    fun imageFeatureIssuesAndStatuses() {
        val image = feat(
            clarity = 0.05f,
            clutter = 0.3f,
            colors = 5,
            lines = listOf(PhotoLine(0.6f, 0.2f, 0.8f, 0.4f, 0.8f))
        )
        val r = GuidanceEngine().update(face(h = 0.29f), richCtx(image = image), 1000L)
        assertFalse(r.allGood)
        assertTrue(r.primary.contains("头部和线条重叠"))
        assertTrue(r.secondary.contains("画面发虚"))
        assertEquals("糊", r.statuses.first { it.label == "清晰" }.detail)
        assertEquals("5色", r.statuses.first { it.label == "颜色" }.detail)
        assertEquals("乱", r.statuses.first { it.label == "背景" }.detail)
        val check = r.checklist.associate { it.label to it.ok }
        assertFalse(check.getValue("关联"))
        assertFalse(check.getValue("减法"))
        assertTrue(check.getValue("主体"))
    }

    @Test
    fun eyeLineRuleForCloseUpOnlyWhenLandmarkAvailable() {
        val face = FaceGeometry(cx = rightX, cy = 0.33f, w = 0.2f, h = 0.36f, eyeLineY = 0.5f)
        val r = GuidanceEngine().update(face, richCtx(), 1000L)
        assertEquals(ShotScale.CLOSE, r.shotScale)
        assertFalse(r.allGood)
        assertEquals("特写把眼睛放到上三分线", r.primary)
        assertEquals("特写：眼睛落在上三分线附近", r.secondary)

        val noLandmark = GuidanceEngine().update(face.copy(eyeLineY = null), richCtx(), 1000L)
        assertTrue(noLandmark.allGood)
    }

    @Test
    fun trianglePresetDrawsThreePoseLines() {
        val pose = body(
            BodyPoint.LEFT_SHOULDER to PhotoPoint(0.4f, 0.4f),
            BodyPoint.RIGHT_SHOULDER to PhotoPoint(0.6f, 0.4f),
            BodyPoint.LEFT_WRIST to PhotoPoint(0.35f, 0.7f),
            BodyPoint.RIGHT_WRIST to PhotoPoint(0.65f, 0.72f)
        )
        val engine = GuidanceEngine()
        engine.selectPreset(CoachPreset.PORTRAIT_TRIANGLE)
        val r = engine.update(face(h = 0.29f), richCtx(body = pose), 1000L)
        assertEquals(CompositionMethod.TRIANGLE, r.composition)
        assertEquals(3, r.guideSegments.size)
        assertEquals("三角", r.statuses.first { it.label == "构图" }.detail)
        assertTrue(r.allGood)
    }

    @Test
    fun noFaceModeHonorsSelectedCenterComposition() {
        val engine = GuidanceEngine()
        engine.selectPreset(CoachPreset.PORTRAIT_CENTER)
        val r = engine.update(null, richCtx(), 1000L)
        assertEquals(CompositionMethod.CENTER, r.composition)
        assertEquals(0.5f, r.targetX, 0.0001f)
        assertEquals(0.38f, r.targetY, 0.0001f)
        assertTrue(r.guideSegments.any { it.x1 == 0.5f && it.x2 == 0.5f })
        assertFalse(r.allGood)
    }
}
