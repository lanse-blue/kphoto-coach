package com.kphoto.coach

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.label.ImageLabeler
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import com.kphoto.coach.core.BodyGeometry
import com.kphoto.coach.core.BodyPoint
import com.kphoto.coach.core.FaceGeometry
import com.kphoto.coach.core.FrameFeatureAnalyzer
import com.kphoto.coach.core.ImageFeatures
import com.kphoto.coach.core.PhotoPoint
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt

data class AnalysisFrame(
    val face: FaceGeometry?,
    /** upright width / height of the analysed bitmap */
    val imageAspect: Float,
    val brightness: Float,
    val faceLuma: Float?,
    val labels: List<String>,
    val timestampMs: Long,
    /** v1: body landmarks from ML Kit Pose (may be null until first result). */
    val body: BodyGeometry? = null,
    /** v1: traditional image features for lines / clarity / colour / balance. */
    val features: ImageFeatures = ImageFeatures()
)

/**
 * ML Kit analyzer for already-upright frames: face detection + landmarks (~10 Hz),
 * pose landmarks (~5 Hz), scene labelling (~0.8 Hz) and a pure-Kotlin image
 * feature pass. Running on an explicitly rotated bitmap keeps every coordinate
 * in one unambiguous upright space. Everything is on-device; no frame leaves
 * the phone.
 *
 * The caller owns [analyze]'s bitmap until the completion callback recycles it.
 */
class CameraAnalyzer(
    private val onFrame: (AnalysisFrame) -> Unit
) {

    private val faceDetector: FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.12f)
            .build()
    )

    private val labeler: ImageLabeler = ImageLabeling.getClient(
        ImageLabelerOptions.Builder()
            .setConfidenceThreshold(0.45f)
            .build()
    )

    private val poseDetector: PoseDetector = PoseDetection.getClient(
        PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
            .build()
    )

    @Volatile private var lastLabelAt = 0L
    @Volatile private var labelsCache: List<String> = emptyList()
    @Volatile private var lastPoseAt = 0L
    @Volatile private var bodyCache: BodyGeometry? = null
    @Volatile private var closed = false

    private var pixels: IntArray? = null
    private var facePixels: IntArray? = null
    private var featurePixels: IntArray? = null

    fun analyze(upright: Bitmap) {
        if (closed) {
            if (!upright.isRecycled) upright.recycle()
            return
        }
        val now = System.currentTimeMillis()
        val w = upright.width.toFloat()
        val h = upright.height.toFloat()
        val input = InputImage.fromBitmap(upright, 0)
        val runLabels = now - lastLabelAt >= 1200L
        val runPose = now - lastPoseAt >= 140L
        val pending = AtomicInteger(1 + (if (runLabels) 1 else 0) + (if (runPose) 1 else 0))
        val faceRef = AtomicReference<FaceGeometry?>(null)
        val faceLumaRef = AtomicReference<Float?>(null)
        val labelRef = AtomicReference<List<String>>(labelsCache)
        val bodyRef = AtomicReference<BodyGeometry?>(bodyCache)
        val brightness = computeBrightness(upright)
        val features = try {
            computeFeatures(upright)
        } catch (t: Throwable) {
            ImageFeatures()
        }
        val aspect = upright.width.toFloat() / upright.height.toFloat()

        val finishOne = Runnable {
            if (pending.decrementAndGet() == 0) {
                if (runLabels) {
                    lastLabelAt = now
                    labelsCache = labelRef.get()
                }
                if (runPose) {
                    lastPoseAt = now
                    bodyCache = bodyRef.get()
                }
                val frame = AnalysisFrame(
                    face = faceRef.get(),
                    imageAspect = aspect,
                    brightness = brightness,
                    faceLuma = faceLumaRef.get(),
                    labels = if (runLabels) labelRef.get() else labelsCache,
                    timestampMs = System.currentTimeMillis(),
                    body = if (runPose) bodyRef.get() else bodyCache,
                    features = features
                )
                try {
                    onFrame(frame)
                } finally {
                    if (!upright.isRecycled) upright.recycle()
                }
            }
        }

        try {
            faceDetector.process(input)
                .addOnSuccessListener { faces ->
                    val main = faces.maxByOrNull {
                        it.boundingBox.width().toLong() * it.boundingBox.height().toLong()
                    }
                    if (main != null) {
                        val b = main.boundingBox
                        val leftEye = main.getLandmark(FaceLandmark.LEFT_EYE)
                        val rightEye = main.getLandmark(FaceLandmark.RIGHT_EYE)
                        val eyeLineY = if (leftEye != null && rightEye != null) {
                            (leftEye.position.y + rightEye.position.y) / 2f / h
                        } else null
                        faceRef.set(
                            FaceGeometry(
                                cx = b.exactCenterX() / w,
                                cy = b.exactCenterY() / h,
                                w = b.width() / w,
                                h = b.height() / h,
                                yaw = main.headEulerAngleY,
                                eyeLineY = eyeLineY
                            )
                        )
                        val left = b.left.coerceIn(0, upright.width)
                        val top = b.top.coerceIn(0, upright.height)
                        val right = b.right.coerceIn(0, upright.width)
                        val bottom = b.bottom.coerceIn(0, upright.height)
                        if (right > left && bottom > top) {
                            faceLumaRef.set(computeFaceLuma(upright, left, top, right, bottom))
                        }
                    }
                }
                .addOnCompleteListener { finishOne.run() }

            if (runLabels) {
                labeler.process(input)
                    .addOnSuccessListener { labels ->
                        labelRef.set(
                            labels.sortedByDescending { it.confidence }
                                .take(6)
                                .map { it.text }
                        )
                    }
                    .addOnCompleteListener { finishOne.run() }
            }

            if (runPose) {
                poseDetector.process(input)
                    .addOnSuccessListener { pose ->
                        val points = linkedMapOf<BodyPoint, PhotoPoint>()
                        for (lm in pose.allPoseLandmarks) {
                            val bp = when (lm.landmarkType) {
                                PoseLandmark.NOSE -> BodyPoint.NOSE
                                PoseLandmark.LEFT_EYE -> BodyPoint.LEFT_EYE
                                PoseLandmark.RIGHT_EYE -> BodyPoint.RIGHT_EYE
                                PoseLandmark.LEFT_SHOULDER -> BodyPoint.LEFT_SHOULDER
                                PoseLandmark.RIGHT_SHOULDER -> BodyPoint.RIGHT_SHOULDER
                                PoseLandmark.LEFT_ELBOW -> BodyPoint.LEFT_ELBOW
                                PoseLandmark.RIGHT_ELBOW -> BodyPoint.RIGHT_ELBOW
                                PoseLandmark.LEFT_WRIST -> BodyPoint.LEFT_WRIST
                                PoseLandmark.RIGHT_WRIST -> BodyPoint.RIGHT_WRIST
                                PoseLandmark.LEFT_HIP -> BodyPoint.LEFT_HIP
                                PoseLandmark.RIGHT_HIP -> BodyPoint.RIGHT_HIP
                                PoseLandmark.LEFT_KNEE -> BodyPoint.LEFT_KNEE
                                PoseLandmark.RIGHT_KNEE -> BodyPoint.RIGHT_KNEE
                                PoseLandmark.LEFT_ANKLE -> BodyPoint.LEFT_ANKLE
                                PoseLandmark.RIGHT_ANKLE -> BodyPoint.RIGHT_ANKLE
                                else -> null
                            } ?: continue
                            val confidence = lm.inFrameLikelihood
                            points[bp] = PhotoPoint(
                                x = (lm.position.x / w).coerceIn(-0.25f, 1.25f),
                                y = (lm.position.y / h).coerceIn(-0.25f, 1.25f),
                                confidence = confidence,
                                inFrame = confidence >= 0.5f
                            )
                        }
                        bodyRef.set(BodyGeometry(points))
                    }
                    .addOnCompleteListener { finishOne.run() }
            }
        } catch (t: Throwable) {
            // If no task was scheduled at all, make sure the bitmap is released.
            if (pending.get() == 1 + (if (runLabels) 1 else 0) + (if (runPose) 1 else 0)) {
                if (!upright.isRecycled) upright.recycle()
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        faceDetector.close()
        labeler.close()
        poseDetector.close()
    }

    /** 160px-wide downscale + pure Kotlin features; ~2-6ms on a mid-range phone. */
    private fun computeFeatures(bitmap: Bitmap): ImageFeatures {
        val fw = 160
        val fh = max(24, (fw.toFloat() * bitmap.height / bitmap.width).roundToInt())
        val small = Bitmap.createScaledBitmap(bitmap, fw, fh, true)
        val arr = featurePixels?.takeIf { it.size >= fw * fh } ?: IntArray(fw * fh).also { featurePixels = it }
        small.getPixels(arr, 0, fw, 0, 0, fw, fh)
        if (small !== bitmap) small.recycle()
        return FrameFeatureAnalyzer.analyze(arr, fw, fh)
    }

    private fun computeBrightness(bitmap: Bitmap): Float {
        val w = bitmap.width
        val h = bitmap.height
        var arr = pixels
        if (arr == null || arr.size < w * h) {
            arr = IntArray(w * h)
            pixels = arr
        }
        bitmap.getPixels(arr, 0, w, 0, 0, w, h)
        var sum = 0.0
        var count = 0
        val step = 12
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p = arr[y * w + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                sum += (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
                count++
                x += step
            }
            y += step
        }
        return if (count == 0) 0.5f else (sum / count).toFloat()
    }

    private fun computeFaceLuma(
        bitmap: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): Float? {
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return null
        var arr = facePixels
        if (arr == null || arr.size < w * h) {
            arr = IntArray(w * h)
            facePixels = arr
        }
        bitmap.getPixels(arr, 0, w, left, top, w, h)
        var sum = 0.0
        var count = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p = arr[y * w + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                sum += (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
                count++
                x += 4
            }
            y += 4
        }
        return if (count == 0) null else (sum / count).toFloat()
    }
}
