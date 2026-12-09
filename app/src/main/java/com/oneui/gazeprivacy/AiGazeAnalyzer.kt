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
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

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
    val rollDeg: Float,
    val eyesOpen: Float,
    val gazeDegX: Float,
    val eyeYawDeg: Float,
    val eyePitchDeg: Float,
    val has3dPose: Boolean,
    val distanceCm: Float,
    val gazeErrorDeg: Float,
    val gazeVecX: Float,
    val gazeVecY: Float,
    val screenHitCm: PointF?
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
                .setOutputFacialTransformationMatrixes(true)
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
        val allMatrices: List<FloatArray> =
            if (result.facialTransformationMatrixes().isPresent) result.facialTransformationMatrixes().get() else emptyList()

        // Measure face bounding boxes and parse 3D transformation matrices to pick owner (closest + centered).
        val boundsList = ArrayList<RectF>(allLandmarks.size)
        val poses3d = ArrayList<Pose3D?>(allLandmarks.size)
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

            val pose3d = parseMatrix3D(allMatrices.getOrNull(i))
            poses3d.add(pose3d)

            val w = box.width()
            val h = box.height()
            val area = w * h
            val distFromCenter = hypot(box.centerX() - 0.5f, box.centerY() - 0.5f)
            val centerBonus = (1f - distFromCenter).coerceIn(0f, 1f)
            val ownerWeight = if (pose3d != null) {
                (35f / pose3d.distCm.coerceAtLeast(15f)).coerceIn(0.05f, 2.5f) + centerBonus * 0.35f
            } else {
                area * 0.65f + centerBonus * 0.08f
            }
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
            val pose3d = poses3d[i]
            val blendshapes = allBlendshapes.getOrNull(i)
            val isOwner = i == ownerIndex

            val pose2d = estimatePose(lms, box)
            val yawDeg = pose3d?.yawDeg ?: pose2d.yawDeg
            val pitchDeg = pose3d?.pitchDeg ?: pose2d.pitchDeg
            val rollDeg = pose3d?.rollDeg ?: 0f

            val eyeSignals = extractEyeSignals(blendshapes, lms)
            val eyesOpen = eyeSignals.eyesOpen
            val eyeYawDeg = eyeSignals.eyeYawDeg
            val eyePitchDeg = eyeSignals.eyePitchDeg

            val faceWidth = box.width()
            val cx = box.centerX()

            val gaze3d = pose3d?.let { computeGaze3D(it, eyeYawDeg, eyePitchDeg) }
            val fallbackVecX = sin(Math.toRadians((yawDeg + eyeYawDeg).toDouble())).toFloat()
            val fallbackVecY = sin(Math.toRadians((pitchDeg + eyePitchDeg).toDouble())).toFloat()
            val gazeVecX = gaze3d?.gx ?: fallbackVecX
            val gazeVecY = gaze3d?.gy ?: fallbackVecY
            val distanceCm = pose3d?.distCm ?: 0f
            val has3dPose = pose3d != null && gaze3d != null
            val gazeErrorDeg = gaze3d?.gazeErrorDeg ?: abs(yawDeg + eyeYawDeg - (0.5f - cx) * 26f)
            val screenHitCm = gaze3d?.screenHitCm

            val verdict: OnlookerVerdict
            val peepScore: Float
            if (isOwner) {
                verdict = OnlookerVerdict.OWNER
                peepScore = 0f
            } else if (sensitivity == AiSensitivity.FAST_ISP) {
                verdict = OnlookerVerdict.PEEPING
                peepScore = 1f
            } else if ((has3dPose && distanceCm > sensitivity.maxDistanceCm) ||
                (!has3dPose && faceWidth < sensitivity.minFaceWidth)
            ) {
                verdict = OnlookerVerdict.TOO_FAR
                peepScore = 0.05f
            } else if (eyesOpen < 0.35f) {
                verdict = OnlookerVerdict.EYES_CLOSED
                peepScore = 0.10f
            } else if (gaze3d != null) {
                if (gaze3d.gz <= 0.08f) {
                    verdict = OnlookerVerdict.LOOKING_AWAY
                    peepScore = 0.05f
                } else {
                    val angScore = (1f - (gaze3d.gazeErrorDeg - 10f).coerceAtLeast(0f) / 32f).coerceIn(0f, 1f)
                    val hitScore = (1f - (gaze3d.missCm - 6f).coerceAtLeast(0f) / 30f).coerceIn(0f, 1f)
                    val proxSpan = (sensitivity.maxDistanceCm - 35f).coerceAtLeast(30f)
                    val proxScore = (1f - (distanceCm - 35f) / proxSpan).coerceIn(0.25f, 1f)
                    peepScore = (
                        angScore * 0.60f +
                            hitScore * 0.20f +
                            eyesOpen.coerceIn(0f, 1f) * 0.10f +
                            proxScore * 0.10f
                        ).coerceIn(0f, 1f)
                    verdict = if (peepScore >= sensitivity.peepThreshold) {
                        OnlookerVerdict.PEEPING
                    } else {
                        OnlookerVerdict.LOOKING_AWAY
                    }
                }
            } else {
                // 2D geometric fallback when a transformation matrix is unavailable.
                val expectedYaw = (0.5f - cx) * 26f
                val effectiveYaw = yawDeg + eyeYawDeg
                val effectivePitch = pitchDeg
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
                    leftIrisNorm = eyeSignals.leftIris,
                    rightIrisNorm = eyeSignals.rightIris,
                    isOwner = isOwner,
                    verdict = verdict,
                    peepScore = peepScore,
                    yawDeg = yawDeg,
                    pitchDeg = pitchDeg,
                    rollDeg = rollDeg,
                    eyesOpen = eyesOpen,
                    gazeDegX = eyeYawDeg,
                    eyeYawDeg = eyeYawDeg,
                    eyePitchDeg = eyePitchDeg,
                    has3dPose = has3dPose,
                    distanceCm = distanceCm,
                    gazeErrorDeg = gazeErrorDeg,
                    gazeVecX = gazeVecX,
                    gazeVecY = gazeVecY,
                    screenHitCm = screenHitCm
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
    private data class EyeSignals(
        val leftIris: PointF?,
        val rightIris: PointF?,
        val eyesOpen: Float,
        val eyeYawDeg: Float,
        val eyePitchDeg: Float
    )
    private data class Pose3D(
        val tx: Float,
        val ty: Float,
        val tz: Float,
        val rx: Float,
        val ry: Float,
        val rz: Float,
        val ux: Float,
        val uy: Float,
        val uz: Float,
        val fx: Float,
        val fy: Float,
        val fz: Float,
        val distCm: Float,
        val yawDeg: Float,
        val pitchDeg: Float,
        val rollDeg: Float
    )
    private data class Gaze3DResult(
        val gx: Float,
        val gy: Float,
        val gz: Float,
        val gazeErrorDeg: Float,
        val missCm: Float,
        val screenHitCm: PointF?
    )

    private fun parseMatrix3D(m: FloatArray?): Pose3D? {
        if (m == null || m.size < 16) return null
        for (v in m) {
            if (!v.isFinite()) return null
        }

        val isRowMajor =
            (abs(m[3]) + abs(m[7]) + abs(m[11])) > (abs(m[12]) + abs(m[13]) + abs(m[14]))

        val rx: Float
        val ry: Float
        val rz: Float
        val ux: Float
        val uy: Float
        val uz: Float
        val fx: Float
        val fy: Float
        val fz: Float
        val tx: Float
        val ty: Float
        val tz: Float

        if (isRowMajor) {
            rx = m[0]; ry = m[4]; rz = m[8]
            ux = m[1]; uy = m[5]; uz = m[9]
            fx = m[2]; fy = m[6]; fz = m[10]
            tx = m[3]; ty = m[7]; tz = m[11]
        } else {
            rx = m[0]; ry = m[1]; rz = m[2]
            ux = m[4]; uy = m[5]; uz = m[6]
            fx = m[8]; fy = m[9]; fz = m[10]
            tx = m[12]; ty = m[13]; tz = m[14]
        }

        if (tz >= -5f || tz <= -600f) return null
        val distCm = sqrt(tx * tx + ty * ty + tz * tz)
        if (!distCm.isFinite() || distCm < 5f || distCm > 650f) return null

        val yawDeg = Math.toDegrees(atan2(fx.toDouble(), fz.toDouble())).toFloat()
        val pitchDeg = Math.toDegrees(atan2((-fy).toDouble(), hypot(fx.toDouble(), fz.toDouble()))).toFloat()
        val rollDeg = Math.toDegrees(atan2(ry.toDouble(), rx.toDouble())).toFloat()

        return Pose3D(
            tx = tx, ty = ty, tz = tz,
            rx = rx, ry = ry, rz = rz,
            ux = ux, uy = uy, uz = uz,
            fx = fx, fy = fy, fz = fz,
            distCm = distCm,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg,
            rollDeg = rollDeg
        )
    }

    private fun computeGaze3D(pose: Pose3D, eyeYawDeg: Float, eyePitchDeg: Float): Gaze3DResult {
        val tanYaw = tan(Math.toRadians(eyeYawDeg.toDouble())).toFloat()
        val tanPitch = tan(Math.toRadians(eyePitchDeg.toDouble())).toFloat()

        val rawGx = pose.fx + pose.rx * tanYaw + pose.ux * tanPitch
        val rawGy = pose.fy + pose.ry * tanYaw + pose.uy * tanPitch
        val rawGz = pose.fz + pose.rz * tanYaw + pose.uz * tanPitch
        val gNorm = sqrt(rawGx * rawGx + rawGy * rawGy + rawGz * rawGz).coerceAtLeast(1e-5f)
        val gx = rawGx / gNorm
        val gy = rawGy / gNorm
        val gz = rawGz / gNorm

        if (gz > 0.08f) {
            val t = -pose.tz / gz
            val hitX = pose.tx + t * gx
            val hitY = pose.ty + t * gy
            val clampedX = hitX.coerceIn(-4.2f, 4.2f)
            val clampedY = hitY.coerceIn(-16.2f, 0.8f)

            val dx = clampedX - pose.tx
            val dy = clampedY - pose.ty
            val dz = -pose.tz
            val dNorm = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-5f)
            val dot = ((gx * dx + gy * dy + gz * dz) / dNorm).coerceIn(-1f, 1f)
            val errorDeg = Math.toDegrees(acos(dot.toDouble())).toFloat()
            val missCm = hypot(hitX - clampedX, hitY - clampedY)
            return Gaze3DResult(
                gx = gx,
                gy = gy,
                gz = gz,
                gazeErrorDeg = errorDeg,
                missCm = missCm,
                screenHitCm = PointF(hitX, hitY)
            )
        } else {
            val dx = -pose.tx
            val dy = -7.5f - pose.ty
            val dz = -pose.tz
            val dNorm = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-5f)
            val dot = ((gx * dx + gy * dy + gz * dz) / dNorm).coerceIn(-1f, 1f)
            val errorDeg = Math.toDegrees(acos(dot.toDouble())).toFloat()
            return Gaze3DResult(
                gx = gx,
                gy = gy,
                gz = gz,
                gazeErrorDeg = errorDeg,
                missCm = 999f,
                screenHitCm = null
            )
        }
    }

    private fun extractEyeSignals(blendshapes: List<Category>?, lms: List<NormalizedLandmark>): EyeSignals {
        var blinkLeft = 0f
        var blinkRight = 0f
        var lookOutLeft = 0f
        var lookInLeft = 0f
        var lookOutRight = 0f
        var lookInRight = 0f
        var lookUpLeft = 0f
        var lookUpRight = 0f
        var lookDownLeft = 0f
        var lookDownRight = 0f
        var hasEyeBlendshapes = false

        if (!blendshapes.isNullOrEmpty()) {
            for (cat in blendshapes) {
                when (cat.categoryName()) {
                    "eyeBlinkLeft" -> blinkLeft = cat.score()
                    "eyeBlinkRight" -> blinkRight = cat.score()
                    "eyeLookOutLeft" -> { lookOutLeft = cat.score(); hasEyeBlendshapes = true }
                    "eyeLookInLeft" -> { lookInLeft = cat.score(); hasEyeBlendshapes = true }
                    "eyeLookOutRight" -> { lookOutRight = cat.score(); hasEyeBlendshapes = true }
                    "eyeLookInRight" -> { lookInRight = cat.score(); hasEyeBlendshapes = true }
                    "eyeLookUpLeft" -> { lookUpLeft = cat.score(); hasEyeBlendshapes = true }
                    "eyeLookUpRight" -> { lookUpRight = cat.score(); hasEyeBlendshapes = true }
                    "eyeLookDownLeft" -> { lookDownLeft = cat.score(); hasEyeBlendshapes = true }
                    "eyeLookDownRight" -> { lookDownRight = cat.score(); hasEyeBlendshapes = true }
                }
            }
        }
        val eyesOpen = if (blendshapes.isNullOrEmpty()) {
            1.0f
        } else {
            (1f - (blinkLeft + blinkRight) * 0.5f).coerceIn(0f, 1f)
        }

        val leftIris = if (lms.size >= 478) PointF(lms[468].x(), lms[468].y()) else null
        val rightIris = if (lms.size >= 478) PointF(lms[473].x(), lms[473].y()) else null

        val irisYawDeg = if (lms.size >= 478) {
            val ratioA = horizontalIrisOffset(lms[33], lms[133], lms[468])
            val ratioB = horizontalIrisOffset(lms[362], lms[263], lms[473])
            ((ratioA + ratioB) * 0.5f * 26f).coerceIn(-18f, 18f)
        } else {
            0f
        }

        val irisPitchDeg = if (lms.size >= 478) {
            val vRatioA = verticalIrisOffset(lms[159], lms[145], lms[468])
            val vRatioB = verticalIrisOffset(lms[386], lms[374], lms[473])
            ((vRatioA + vRatioB) * 0.5f * 24f).coerceIn(-18f, 18f)
        } else {
            0f
        }

        val blendYawDeg = ((lookOutLeft + lookInRight) * 0.5f - (lookInLeft + lookOutRight) * 0.5f) * 28f
        val blendPitchDeg = ((lookUpLeft + lookUpRight) * 0.5f - (lookDownLeft + lookDownRight) * 0.5f) * 26f

        val eyeYawDeg = if (hasEyeBlendshapes) {
            (blendYawDeg * 0.5f + irisYawDeg * 0.5f).coerceIn(-22f, 22f)
        } else {
            irisYawDeg.coerceIn(-22f, 22f)
        }

        val eyePitchDeg = if (hasEyeBlendshapes) {
            (blendPitchDeg * 0.75f + irisPitchDeg * 0.25f).coerceIn(-22f, 22f)
        } else {
            irisPitchDeg.coerceIn(-22f, 22f)
        }

        return EyeSignals(
            leftIris = leftIris,
            rightIris = rightIris,
            eyesOpen = eyesOpen,
            eyeYawDeg = eyeYawDeg,
            eyePitchDeg = eyePitchDeg
        )
    }

    private fun verticalIrisOffset(
        lid1: NormalizedLandmark,
        lid2: NormalizedLandmark,
        iris: NormalizedLandmark
    ): Float {
        val topY = min(lid1.y(), lid2.y())
        val bottomY = max(lid1.y(), lid2.y())
        val span = (bottomY - topY).coerceAtLeast(0.004f)
        // Image +Y points downward; OpenGL/head +Y pitch points upward.
        return (0.5f - (iris.y() - topY) / span).coerceIn(-0.45f, 0.45f)
    }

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
