package com.kphoto.coach

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Task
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
import java.util.concurrent.Executors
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
    val session: Long,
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
 * analyze takes ownership. All task completions run on the same worker.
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

    private val worker = Executors.newSingleThreadExecutor()
    private val gate = FrameGate()
    val busy get() = gate.busy
    val session get() = gate.session
    fun invalidateSession() = gate.invalidate()
    private var cacheSession = -1L
    private var lastLabelAt = 0L
    private var labelsCache: List<String> = emptyList()
    private var lastPoseAt = 0L
    private var bodyCache: BodyGeometry? = null

    private var pixels: IntArray? = null
    private var featurePixels: IntArray? = null

    fun analyze(upright: Bitmap) {
        val ticket = gate.begin()
        if (ticket == null) {
            upright.recycle()
            return
        }
        worker.execute {
            try {
                processFrame(upright, ticket)
            } catch (e: Exception) {
                Log.w("CameraAnalyzer", "Frame preparation failed", e)
                releaseFrame(upright)
            }
        }
    }

    private fun releaseFrame(bitmap: Bitmap) {
        bitmap.recycle()
        if (gate.finish()) dispose()
    }

    private fun processFrame(upright: Bitmap, ticket: Long) {
        val now = SystemClock.elapsedRealtime()
        val w = upright.width.toFloat()
        val h = upright.height.toFloat()
        val input = InputImage.fromBitmap(upright, 0)
        val runLabels = ticket != cacheSession || now - lastLabelAt >= 1200L
        val runPose = ticket != cacheSession || now - lastPoseAt >= 140L
        var pending = 1 // scheduling holds one reference even if a detector throws
        var face: FaceGeometry? = null
        var faceLuma: Float? = null
        val brightness = computeBrightness(upright)
        val features = try {
            computeFeatures(upright)
        } catch (t: Throwable) {
            ImageFeatures()
        }
        val aspect = upright.width.toFloat() / upright.height.toFloat()

        cacheSession = ticket
        fun finishOne() {
            if (--pending != 0) return
            try {
                if (ticket == session) onFrame(AnalysisFrame(
                    face = face,
                    imageAspect = aspect,
                    brightness = brightness,
                    faceLuma = faceLuma,
                    labels = labelsCache,
                    timestampMs = now,
                    session = ticket,
                    body = bodyCache,
                    features = features
                ))
            } finally {
                releaseFrame(upright)
            }
        }

        fun <T> submit(start: () -> Task<T>, accept: (T) -> Unit) {
            val task = try { start() } catch (e: Exception) {
                Log.w("CameraAnalyzer", "Detector unavailable", e)
                return
            }
            pending++
            task.addOnCompleteListener(worker) {
                try {
                    if (it.isSuccessful && ticket == session) accept(it.result)
                } catch (e: Exception) {
                    Log.w("CameraAnalyzer", "Invalid detector result", e)
                } finally {
                    finishOne()
                }
            }
        }

        submit({ faceDetector.process(input) }) { faces ->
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
                face = FaceGeometry(
                    cx = b.exactCenterX() / w,
                    cy = b.exactCenterY() / h,
                    w = b.width() / w,
                    h = b.height() / h,
                    yaw = main.headEulerAngleY,
                    eyeLineY = eyeLineY
                )
                val left = b.left.coerceIn(0, upright.width)
                val top = b.top.coerceIn(0, upright.height)
                val right = b.right.coerceIn(0, upright.width)
                val bottom = b.bottom.coerceIn(0, upright.height)
                if (right > left && bottom > top) {
                    faceLuma = sampleLuma(pixels!!, upright.width, left, top, right, bottom, 4)
                }
            }
        }

        if (runLabels) {
            lastLabelAt = now
            labelsCache = emptyList()
            submit({ labeler.process(input) }) { labels ->
                labelsCache = labels.sortedByDescending { it.confidence }
                    .take(6)
                    .map { it.text }
            }
        }

        if (runPose) {
            lastPoseAt = now
            bodyCache = null
            submit({ poseDetector.process(input) }) { pose ->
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
                bodyCache = BodyGeometry(points)
            }
        }
        finishOne()
    }

    fun close() {
        if (gate.close()) worker.execute { dispose() }
    }

    private fun dispose() {
        worker.shutdown()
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
        return sampleLuma(arr, w, 0, 0, w, h, 12)
    }
}
