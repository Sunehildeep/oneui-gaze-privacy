package com.oneui.gazeprivacy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.media.Image
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.Category
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class OnlookerVerdict {
    OWNER,
    PEEPING,
    LOOKING_AWAY,
    EYES_CLOSED,
    TOO_FAR
}

data class AiFaceResult(
    val boundsNorm: RectF,
    val leftIrisNorm: PointF?,
    val rightIrisNorm: PointF?,
    val isOwner: Boolean,
    val verdict: OnlookerVerdict,
    val peepScore: Float,
    val yawDeg: Float,
    val pitchDeg: Float,
    val eyesOpen: Float,
    val gazeDegX: Float
)

data class AiFrameResult(
    val faces: List<AiFaceResult>,
    val activePeepers: Int,
    val ignoredFaces: Int,
    val maxPeepScore: Float,
    val inferenceMs: Long
)

class AiGazeAnalyzer(context: Context) {

    private val lock = Any()
    private var landmarker: FaceLandmarker? = null
    private var initFailed = false

    private var argbBuffer: IntArray? = null
    private var yBuffer: ByteArray? = null
    private var uBuffer: ByteArray? = null
    private var vBuffer: ByteArray? = null
    private var reusableBitmap: Bitmap? = null

    init {
        try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                .build()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setNumFaces(4)
                .setMinFaceDetectionConfidence(0.42f)
                .setMinFacePresenceConfidence(0.42f)
                .setMinTrackingConfidence(0.42f)
                .setOutputFaceBlendshapes(true)
                .setOutputFacialTransformationMatrixes(false)
                .build()
            landmarker = FaceLandmarker.createFromOptions(context.applicationContext, options)
            Log.i(TAG, "MediaPipe FaceLandmarker initialized ($MODEL_ASSET)")
        } catch (t: Throwable) {
            initFailed = true
            Log.e(TAG, "Failed to initialize FaceLandmarker", t)
        }
    }

    fun isReady(): Boolean = landmarker != null && !initFailed

    fun analyzeImage(
        image: Image,
        sensorOrientation: Int,
        sensitivity: AiSensitivity
    ): AiFrameResult? {
        val t0 = SystemClock.elapsedRealtime()
        if (!isReady()) return null
        val bitmap = yuv420ToUprightPortraitBitmap(image, sensorOrientation) ?: return null

        val result: FaceLandmarkerResult = synchronized(lock) {
            val active = landmarker ?: return null
            val mpImage = BitmapImageBuilder(bitmap).build()
            active.detect(mpImage)
        }

        val inferenceMs = SystemClock.elapsedRealtime() - t0
        return scoreResult(result, sensitivity, inferenceMs)
    }

    fun close() {
        synchronized(lock) {
            try {
                landmarker?.close()
            } catch (_: Throwable) {
            }
            landmarker = null
            reusableBitmap = null
            argbBuffer = null
            yBuffer = null
            uBuffer = null
            vBuffer = null
        }
    }

    private fun scoreResult(
        result: FaceLandmarkerResult,
        sensitivity: AiSensitivity,
        inferenceMs: Long
    ): AiFrameResult {
        val allLandmarks = result.faceLandmarks()
        if (allLandmarks.isEmpty()) {
            return AiFrameResult(emptyList(), 0, 0, 0f, inferenceMs)
        }

        val allBlendshapes: List<List<Category>> =
            if (result.faceBlendshapes().isPresent) result.faceBlendshapes().get() else emptyList()

        // Measure face bounding boxes and pick owner (closest + centered).
        val boundsList = ArrayList<RectF>(allLandmarks.size)
        var ownerIndex = 0
        var bestOwnerWeight = -1f

        for (i in allLandmarks.indices) {
            val lms = allLandmarks[i]
            var minX = 1f
            var minY = 1f
            var maxX = 0f
            var maxY = 0f
            for (lm in lms) {
                val x = lm.x()
                val y = lm.y()
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            val box = RectF(
                minX.coerceIn(0f, 1f),
                minY.coerceIn(0f, 1f),
                maxX.coerceIn(0f, 1f),
                maxY.coerceIn(0f, 1f)
            )
            boundsList.add(box)

            val w = box.width()
            val h = box.height()
            val area = w * h
            val dist = hypot(box.centerX() - 0.5f, box.centerY() - 0.5f)
            val ownerWeight = area * 0.65f + (1f - dist).coerceIn(0f, 1f) * 0.08f
            if (ownerWeight > bestOwnerWeight) {
                bestOwnerWeight = ownerWeight
                ownerIndex = i
            }
        }

        val scoredFaces = ArrayList<AiFaceResult>(allLandmarks.size)
        var activePeepers = 0
        var ignoredFaces = 0
        var maxPeepScore = 0f

        for (i in allLandmarks.indices) {
            val lms = allLandmarks[i]
            val box = boundsList[i]
            val blendshapes = allBlendshapes.getOrNull(i)
            val isOwner = i == ownerIndex

            val pose = estimatePose(lms, box)
            val eyesOpen = estimateEyeOpenness(blendshapes)
            val irisInfo = estimateIrisAndGaze(lms)

            val faceWidth = box.width()
            val cx = box.centerX()

            val verdict: OnlookerVerdict
            val peepScore: Float
            if (isOwner) {
                verdict = OnlookerVerdict.OWNER
                peepScore = 0f
            } else if (sensitivity == AiSensitivity.FAST_ISP) {
                verdict = OnlookerVerdict.PEEPING
                peepScore = 1f
            } else if (faceWidth < sensitivity.minFaceWidth) {
                verdict = OnlookerVerdict.TOO_FAR
                peepScore = 0.05f
            } else if (eyesOpen < 0.35f) {
                verdict = OnlookerVerdict.EYES_CLOSED
                peepScore = 0.10f
            } else {
                // Onlooker sitting on left/right side must angle slightly toward screen center (cx=0.5).
                val expectedYaw = (0.5f - cx) * 26f
                val effectiveYaw = pose.yawDeg + irisInfo.gazeDegX
                val effectivePitch = pose.pitchDeg
                val yawDelta = (abs(effectiveYaw - expectedYaw) - 14f).coerceAtLeast(0f)
                val pitchDelta = (abs(effectivePitch - 4f) - 16f).coerceAtLeast(0f)

                val yawScore = (1f - yawDelta / 30f).coerceIn(0f, 1f)
                val pitchScore = (1f - pitchDelta / 30f).coerceIn(0f, 1f)
                val proxScore = ((faceWidth - sensitivity.minFaceWidth) / 0.12f).coerceIn(0.35f, 1f)

                peepScore = (
                    yawScore * 0.50f +
                        pitchScore * 0.25f +
                        eyesOpen.coerceIn(0f, 1f) * 0.15f +
                        proxScore * 0.10f
                    ).coerceIn(0f, 1f)

                verdict = if (peepScore >= sensitivity.peepThreshold) {
                    OnlookerVerdict.PEEPING
                } else {
                    OnlookerVerdict.LOOKING_AWAY
                }
            }

            if (!isOwner) {
                if (verdict == OnlookerVerdict.PEEPING) {
                    activePeepers++
                    if (peepScore > maxPeepScore) maxPeepScore = peepScore
                } else {
                    ignoredFaces++
                }
            }

            scoredFaces.add(
                AiFaceResult(
                    boundsNorm = box,
                    leftIrisNorm = irisInfo.leftIris,
                    rightIrisNorm = irisInfo.rightIris,
                    isOwner = isOwner,
                    verdict = verdict,
                    peepScore = peepScore,
                    yawDeg = pose.yawDeg,
                    pitchDeg = pose.pitchDeg,
                    eyesOpen = eyesOpen,
                    gazeDegX = irisInfo.gazeDegX
                )
            )
        }

        return AiFrameResult(
            faces = scoredFaces,
            activePeepers = activePeepers,
            ignoredFaces = ignoredFaces,
            maxPeepScore = maxPeepScore,
            inferenceMs = inferenceMs
        )
    }

    private data class HeadPose(val yawDeg: Float, val pitchDeg: Float)
    private data class IrisGaze(val leftIris: PointF?, val rightIris: PointF?, val gazeDegX: Float)

    private fun estimatePose(lms: List<NormalizedLandmark>, box: RectF): HeadPose {
        if (lms.size < 460) return HeadPose(0f, 0f)
        val nose = lms[1]
        val leftCheek = lms[234]
        val rightCheek = lms[454]
        val forehead = lms[10]
        val chin = lms[152]

        val faceW = max(abs(rightCheek.x() - leftCheek.x()), box.width()).coerceAtLeast(0.05f)
        val faceH = max(abs(chin.y() - forehead.y()), box.height()).coerceAtLeast(0.05f)

        val midCheekX = (leftCheek.x() + rightCheek.x()) * 0.5f
        val midEyeY = (forehead.y() * 0.42f + chin.y() * 0.58f)

        val normYaw = ((nose.x() - midCheekX) / (faceW * 0.5f)).coerceIn(-1.2f, 1.2f)
        val normPitch = ((nose.y() - midEyeY) / (faceH * 0.45f)).coerceIn(-1.2f, 1.2f)

        // Approximate degrees directly from 3D nose-cheek projection.
        val dzCheeks = leftCheek.z() - rightCheek.z()
        val yawFromZ = Math.toDegrees(atan2(dzCheeks.toDouble(), faceW.toDouble())).toFloat()
        val yawDeg = (normYaw * 45f * 0.65f + yawFromZ * 0.35f)
        val pitchDeg = normPitch * 40f
        return HeadPose(yawDeg = yawDeg, pitchDeg = pitchDeg)
    }

    private fun estimateEyeOpenness(blendshapes: List<Category>?): Float {
        if (blendshapes.isNullOrEmpty()) return 1.0f
        var blinkLeft = 0f
        var blinkRight = 0f
        for (cat in blendshapes) {
            when (cat.categoryName()) {
                "eyeBlinkLeft" -> blinkLeft = cat.score()
                "eyeBlinkRight" -> blinkRight = cat.score()
            }
        }
        return (1f - (blinkLeft + blinkRight) * 0.5f).coerceIn(0f, 1f)
    }

    private fun estimateIrisAndGaze(lms: List<NormalizedLandmark>): IrisGaze {
        if (lms.size < 478) return IrisGaze(null, null, 0f)
        val irisA = lms[468]
        val irisB = lms[473]

        // Eye sockets: (33, 133) and (362, 263). Measure horizontal displacement in portrait image space.
        val ratioA = horizontalIrisOffset(lms[33], lms[133], irisA)
        val ratioB = horizontalIrisOffset(lms[362], lms[263], irisB)
        val avgOffset = (ratioA + ratioB) * 0.5f
        return IrisGaze(
            leftIris = PointF(irisA.x(), irisA.y()),
            rightIris = PointF(irisB.x(), irisB.y()),
            gazeDegX = (avgOffset * 24f).coerceIn(-16f, 16f)
        )
    }

    private fun horizontalIrisOffset(
        c1: NormalizedLandmark,
        c2: NormalizedLandmark,
        iris: NormalizedLandmark
    ): Float {
        val leftX = min(c1.x(), c2.x())
        val rightX = max(c1.x(), c2.x())
        val span = (rightX - leftX).coerceAtLeast(0.005f)
        return ((iris.x() - leftX) / span - 0.5f).coerceIn(-0.45f, 0.45f)
    }

    private fun yuv420ToUprightPortraitBitmap(image: Image, sensorOrientation: Int): Bitmap? {
        val planes = image.planes
        if (planes.size < 3) return null
        val srcW = image.width
        val srcH = image.height
        if (srcW <= 0 || srcH <= 0) return null

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val ySize = yBuf.remaining()
        val uSize = uBuf.remaining()
        val vSize = vBuf.remaining()

        val yBytes = ensureByteBuffer(yBuffer, ySize).also { yBuffer = it }
        val uBytes = ensureByteBuffer(uBuffer, uSize).also { uBuffer = it }
        val vBytes = ensureByteBuffer(vBuffer, vSize).also { vBuffer = it }
        yBuf.get(yBytes, 0, ySize)
        uBuf.get(uBytes, 0, uSize)
        vBuf.get(vBytes, 0, vSize)

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride

        val rotated = sensorOrientation == 90 || sensorOrientation == 270
        val outW = if (rotated) srcH else srcW
        val outH = if (rotated) srcW else srcH
        val total = outW * outH

        val argb = if (argbBuffer?.size == total) {
            argbBuffer!!
        } else {
            IntArray(total).also { argbBuffer = it }
        }

        val bmp = if (reusableBitmap?.width == outW && reusableBitmap?.height == outH) {
            reusableBitmap!!
        } else {
            Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).also { reusableBitmap = it }
        }

        var idx = 0
        for (oy in 0 until outH) {
            for (ox in 0 until outW) {
                val sx: Int
                val sy: Int
                when (sensorOrientation) {
                    270 -> {
                        sx = srcW - 1 - oy
                        sy = srcH - 1 - ox
                    }
                    90 -> {
                        sx = oy
                        sy = ox
                    }
                    180 -> {
                        sx = ox
                        sy = srcH - 1 - oy
                    }
                    else -> {
                        sx = srcW - 1 - ox
                        sy = oy
                    }
                }

                val yIdx = sy * yRowStride + sx * yPixStride
                val uvX = sx shr 1
                val uvY = sy shr 1
                val uIdx = uvY * uRowStride + uvX * uPixStride
                val vIdx = uvY * vRowStride + uvX * vPixStride

                val yVal = yBytes[yIdx].toInt() and 0xFF
                val uVal = (uBytes[uIdx].toInt() and 0xFF) - 128
                val vVal = (vBytes[vIdx].toInt() and 0xFF) - 128

                var r = yVal + ((1436 * vVal) shr 10)
                var g = yVal - ((352 * uVal + 731 * vVal) shr 10)
                var b = yVal + ((1815 * uVal) shr 10)

                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255

                argb[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        bmp.setPixels(argb, 0, outW, 0, 0, outW, outH)
        return bmp
    }

    private fun ensureByteBuffer(existing: ByteArray?, needed: Int): ByteArray {
        return if (existing != null && existing.size >= needed) existing else ByteArray(needed)
    }

    companion object {
        private const val TAG = "AiGazeAnalyzer"
        private const val MODEL_ASSET = "face_landmarker.task"
    }
}
