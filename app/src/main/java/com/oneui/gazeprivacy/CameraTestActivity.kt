package com.oneui.gazeprivacy

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import android.util.Range
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class CameraTestActivity : Activity(), TextureView.SurfaceTextureListener {

    private lateinit var prefs: Prefs
    private lateinit var cameraManager: CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var islandBanner: TextView
    private lateinit var textureView: TextureView
    private lateinit var overlayView: FaceOverlayView
    private lateinit var countsText: TextView
    private lateinit var detailText: TextView
    private lateinit var simButton: TextView
    private lateinit var simGazeButton: TextView

    private val aiExecutor = Executors.newSingleThreadExecutor()
    private val aiBusy = AtomicBoolean(false)
    @Volatile private var aiAnalyzer: AiGazeAnalyzer? = null

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var aiImageReader: ImageReader? = null

    private var surfaceReady = false
    private var resumeActive = false
    private var sessionGen = 0

    private var previewSize = Size(640, 480)
    private var aiSize = Size(320, 240)
    private var sensorOrientation = 270
    private var faceDetectMode = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
    private var fpsRange: Range<Int>? = null

    private var lastAiMs = 0L
    private var loggedAiSample = false

    private var realFaceCount = 0
    private var aiActivePeepers = 0
    private var aiIgnoredFaces = 0
    private var aiMaxConfidence = 0
    private var lastInferenceMs = 0L

    private var simulateSecondPerson = false
    private var simLookingAtScreen = true

    private var peepActive = false
    private var triggerPending = false
    private var cooldownPending = false
    private var cooldownDeadlineMs = 0L

    private val openAfterYieldRunnable = Runnable {
        if (resumeActive && surfaceReady) {
            openFrontCamera()
        }
    }

    private val triggerRunnable = Runnable {
        triggerPending = false
        if (currentTotalPeepers() >= 1) {
            activateTestPeep()
        } else {
            updateStatusUi()
        }
    }

    private val clearRunnable = Runnable {
        cooldownPending = false
        clearTestPeep(updateUi = true)
    }

    private val countdownTickRunnable = object : Runnable {
        override fun run() {
            if (cooldownPending) {
                updateStatusUi()
                mainHandler.postDelayed(this, 200L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        cameraManager = getSystemService(CameraManager::class.java)
        buildUi()
        aiExecutor.execute {
            aiAnalyzer = AiGazeAnalyzer(applicationContext)
        }
    }

    override fun onResume() {
        super.onResume()
        resumeActive = true
        loggedAiSample = false
        ensureWorker()
        LiveServiceState.cameraTestActive = true
        if (LiveServiceState.serviceRunning) {
            startService(
                Intent(this, GazeMonitorService::class.java).setAction(GazeMonitorService.ACTION_REFRESH_POLICY)
            )
            mainHandler.postDelayed(openAfterYieldRunnable, 250L)
        } else if (surfaceReady) {
            openFrontCamera()
        }
        updateStatusUi()
    }

    override fun onPause() {
        resumeActive = false
        mainHandler.removeCallbacks(openAfterYieldRunnable)
        mainHandler.removeCallbacks(triggerRunnable)
        mainHandler.removeCallbacks(clearRunnable)
        mainHandler.removeCallbacks(countdownTickRunnable)
        triggerPending = false
        cooldownPending = false

        closeCameraSync()
        clearTestPeep(updateUi = false)

        LiveServiceState.cameraTestActive = false
        if (LiveServiceState.serviceRunning) {
            startService(
                Intent(this, GazeMonitorService::class.java).setAction(GazeMonitorService.ACTION_REFRESH_POLICY)
            )
        }
        super.onPause()
    }

    override fun onDestroy() {
        aiExecutor.execute {
            aiAnalyzer?.close()
            aiAnalyzer = null
        }
        aiExecutor.shutdown()
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        super.onDestroy()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceReady = true
        applyTextureTransform(width, height)
        if (resumeActive && cameraDevice == null) {
            mainHandler.removeCallbacks(openAfterYieldRunnable)
            if (LiveServiceState.serviceRunning) {
                mainHandler.postDelayed(openAfterYieldRunnable, 250L)
            } else {
                openFrontCamera()
            }
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        applyTextureTransform(width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        surfaceReady = false
        closeCameraSync()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.window_bg))
            setPadding(dp(16), dp(20), dp(16), dp(20))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(12))
        }
        val backBtn = TextView(this).apply {
            text = "‹ Back"
            setTextColor(getColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(8), dp(6), dp(14), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
        }
        val titleTv = TextView(this).apply {
            text = "Live AI Camera Test"
            setTextColor(getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        topBar.addView(backBtn)
        topBar.addView(titleTv)
        root.addView(topBar)

        islandBanner = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        root.addView(
            islandBanner,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        )

        val previewContainer = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(24).toFloat()
            }
            clipToOutline = true
        }
        textureView = TextureView(this).apply {
            surfaceTextureListener = this@CameraTestActivity
        }
        overlayView = FaceOverlayView(this)
        previewContainer.addView(
            textureView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        previewContainer.addView(
            overlayView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        root.addView(
            previewContainer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = dp(12)
            }
        )

        val infoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(18), dp(14), dp(18), dp(16))
        }
        countsText = TextView(this).apply {
            setTextColor(getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        detailText = TextView(this).apply {
            setTextColor(getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(12))
        }
        simButton = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleSimulatedSecondPerson() }
        }
        simGazeButton = TextView(this).apply {
            setTextColor(getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_btn_secondary)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
            setOnClickListener { toggleSimulatedGazeDirection() }
        }

        infoCard.addView(countsText)
        infoCard.addView(detailText)
        infoCard.addView(simButton)
        infoCard.addView(simGazeButton)
        root.addView(infoCard)

        setContentView(root)
        updateStatusUi()
    }

    private fun toggleSimulatedSecondPerson() {
        simulateSecondPerson = !simulateSecondPerson
        if (!simulateSecondPerson) {
            simLookingAtScreen = true
        }
        overlayView.setSimulatedState(simulateSecondPerson, simLookingAtScreen)
        evaluatePeepState()
        updateStatusUi()
    }

    private fun toggleSimulatedGazeDirection() {
        simLookingAtScreen = !simLookingAtScreen
        overlayView.setSimulatedState(simulateSecondPerson, simLookingAtScreen)
        evaluatePeepState()
        updateStatusUi()
    }

    private fun ensureWorker() {
        if (workerThread == null) {
            workerThread = HandlerThread("CameraTestThread").apply { start() }
            workerHandler = Handler(workerThread!!.looper)
        }
    }

    private fun openFrontCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val handler = workerHandler ?: return
        val frontId = findFrontCameraId() ?: return
        val st = textureView.surfaceTexture ?: return

        val gen = ++sessionGen
        handler.post {
            closeCameraInternal()
            try {
                cameraManager.openCamera(
                    frontId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (!resumeActive || gen != sessionGen) {
                                camera.close()
                                return
                            }
                            cameraDevice = camera
                            startPreviewSession(camera, st, gen)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            if (cameraDevice === camera) cameraDevice = null
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            Log.e(TAG, "Camera error $error")
                            camera.close()
                            if (cameraDevice === camera) cameraDevice = null
                        }
                    },
                    handler
                )
            } catch (cae: CameraAccessException) {
                Log.e(TAG, "Failed to open front camera", cae)
            } catch (se: SecurityException) {
                Log.e(TAG, "Camera security error", se)
            }
        }
    }

    private fun findFrontCameraId(): String? {
        return try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT) {
                    continue
                }
                val modes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                    ?: continue
                faceDetectMode = when {
                    modes.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL) ->
                        CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
                    modes.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) ->
                        CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
                    else -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
                }
                if (faceDetectMode == CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) continue

                sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
                fpsRange = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.minWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                previewSize = choosePreviewSize(map?.getOutputSizes(SurfaceTexture::class.java))
                aiSize = chooseAiYuvSize(map?.getOutputSizes(ImageFormat.YUV_420_888))
                mainHandler.post {
                    if (textureView.isAvailable) {
                        applyTextureTransform(textureView.width, textureView.height)
                    }
                }
                return id
            }
            null
        } catch (t: Throwable) {
            Log.e(TAG, "Error finding front camera", t)
            null
        }
    }

    private fun choosePreviewSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(640, 480)
        val candidates = sizes.filter { it.width <= 1280 && it.height <= 960 && it.width >= 480 }
        val pool = if (candidates.isNotEmpty()) candidates else sizes.toList()
        return pool.minByOrNull { size ->
            val ratioDiff = abs(size.width.toFloat() / size.height.toFloat() - 4f / 3f)
            ratioDiff * 10f + abs(size.width - 960) / 1000f
        } ?: Size(640, 480)
    }

    private fun chooseAiYuvSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(320, 240)
        val sorted = sizes.sortedBy { it.width.toLong() * it.height.toLong() }
        return sorted.firstOrNull { it.width >= 320 && it.height >= 240 } ?: sorted.first()
    }

    private fun startPreviewSession(camera: CameraDevice, st: SurfaceTexture, gen: Int) {
        val handler = workerHandler ?: return
        try {
            st.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface?.release()
            val surface = Surface(st)
            previewSurface = surface

            aiImageReader?.close()
            aiImageReader = ImageReader.newInstance(
                aiSize.width,
                aiSize.height,
                ImageFormat.YUV_420_888,
                3
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val now = SystemClock.elapsedRealtime()
                    if (!resumeActive || gen != sessionGen || now - lastAiMs < 140L || aiBusy.get()) {
                        try {
                            reader.acquireLatestImage()?.close()
                        } catch (_: Throwable) {
                        }
                        return@setOnImageAvailableListener
                    }

                    val img = try {
                        reader.acquireLatestImage()
                    } catch (_: Throwable) {
                        null
                    } ?: return@setOnImageAvailableListener

                    if (!aiBusy.compareAndSet(false, true)) {
                        img.close()
                        return@setOnImageAvailableListener
                    }

                    lastAiMs = now
                    aiExecutor.execute {
                        try {
                            val analyzer = aiAnalyzer ?: AiGazeAnalyzer(applicationContext).also { aiAnalyzer = it }
                            val res = analyzer.analyzeImage(img, sensorOrientation, prefs.aiSensitivity)
                            if (res != null && resumeActive && gen == sessionGen) {
                                mainHandler.post { onAiFrameAnalyzed(res) }
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "AI preview frame skipped", t)
                        } finally {
                            try {
                                img.close()
                            } catch (_: Throwable) {
                            }
                            aiBusy.set(false)
                        }
                    }
                }, handler)
            }

            val yuvSurface = aiImageReader!!.surface
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(surface, yuvSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!resumeActive || gen != sessionGen) {
                            session.close()
                            return
                        }
                        captureSession = session
                        try {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                                addTarget(yuvSurface)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, faceDetectMode)
                                fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                            }
                            session.setRepeatingRequest(
                                req.build(),
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        session: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult
                                    ) {
                                        if (!resumeActive || gen != sessionGen) return
                                        val ispCount = result.get(CaptureResult.STATISTICS_FACES)?.size ?: 0
                                        if (ispCount == 0 && realFaceCount != 0) {
                                            mainHandler.post {
                                                realFaceCount = 0
                                                aiActivePeepers = 0
                                                aiIgnoredFaces = 0
                                                aiMaxConfidence = 0
                                                overlayView.setAiFaces(emptyList())
                                                evaluatePeepState()
                                                updateStatusUi()
                                            }
                                        }
                                    }
                                },
                                handler
                            )
                            Log.i(
                                TAG,
                                "Front AI preview active (preview=${previewSize.width}x${previewSize.height}, ai=${aiSize.width}x${aiSize.height}, sensor=$sensorOrientation)"
                            )
                        } catch (t: Throwable) {
                            Log.e(TAG, "Repeating request failed", t)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        session.close()
                        Log.e(TAG, "Preview session configure failed")
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed creating preview session", t)
        }
    }

    private fun applyTextureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return

        val rotated = sensorOrientation == 90 || sensorOrientation == 270
        val bufW = if (rotated) previewSize.height.toFloat() else previewSize.width.toFloat()
        val bufH = if (rotated) previewSize.width.toFloat() else previewSize.height.toFloat()

        val scaleToFill = maxOf(viewWidth / bufW, viewHeight / bufH)
        val sx = (bufW * scaleToFill) / viewWidth.toFloat()
        val sy = (bufH * scaleToFill) / viewHeight.toFloat()

        val matrix = Matrix()
        matrix.setScale(sx, sy, viewWidth / 2f, viewHeight / 2f)
        textureView.setTransform(matrix)
        overlayView.setCropScale(sx, sy)
    }

    private fun onAiFrameAnalyzed(res: AiFrameResult) {
        overlayView.setAiFaces(res.faces)
        lastInferenceMs = res.inferenceMs
        realFaceCount = res.faces.size
        aiActivePeepers = res.activePeepers
        aiIgnoredFaces = res.ignoredFaces
        aiMaxConfidence = (res.maxPeepScore * 100f).toInt().coerceIn(0, 100)

        if (!loggedAiSample && res.faces.isNotEmpty()) {
            val owner = res.faces.firstOrNull { it.isOwner } ?: res.faces.first()
            val hitText = owner.screenHitCm?.let { "${it.x.toInt()},${it.y.toInt()}" } ?: "none"
            Log.i(
                TAG,
                "AI 3D ms=${res.inferenceMs} faces=${res.faces.size} has3d=${owner.has3dPose} distCm=${owner.distanceCm.toInt()} yaw=${owner.yawDeg.toInt()} pitch=${owner.pitchDeg.toInt()} roll=${owner.rollDeg.toInt()} eyeYaw=${owner.eyeYawDeg.toInt()} eyePitch=${owner.eyePitchDeg.toInt()} gazeErr=${owner.gazeErrorDeg.toInt()} eyesOpen=${"%.2f".format(owner.eyesOpen)} hit=$hitText"
            )
            loggedAiSample = true
        }

        evaluatePeepState()
        updateStatusUi()
    }

    private fun currentTotalPeepers(): Int {
        val simPeeping = if (simulateSecondPerson && simLookingAtScreen && realFaceCount >= 1) 1 else 0
        return aiActivePeepers + simPeeping
    }

    private fun evaluatePeepState() {
        if (currentTotalPeepers() >= 1) {
            if (cooldownPending) {
                mainHandler.removeCallbacks(clearRunnable)
                mainHandler.removeCallbacks(countdownTickRunnable)
                cooldownPending = false
            }
            if (!peepActive && !triggerPending) {
                val debounce = prefs.debounceMs
                if (debounce <= 0L) {
                    activateTestPeep()
                } else {
                    triggerPending = true
                    mainHandler.postDelayed(triggerRunnable, debounce)
                }
            }
        } else {
            if (triggerPending) {
                mainHandler.removeCallbacks(triggerRunnable)
                triggerPending = false
            }
            if (peepActive && !cooldownPending) {
                cooldownPending = true
                cooldownDeadlineMs = System.currentTimeMillis() + prefs.cooldownMs
                mainHandler.postDelayed(clearRunnable, prefs.cooldownMs)
                mainHandler.post(countdownTickRunnable)
            }
        }
    }

    private fun activateTestPeep() {
        val wasActive = peepActive
        peepActive = true
        val conf = if (aiActivePeepers > 0) aiMaxConfidence else 94
        val totalVisible = realFaceCount + (if (simulateSecondPerson) 1 else 0)
        Log.i(
            TAG,
            "AI peep triggered peepers=${currentTotalPeepers()} real=$realFaceCount sim=$simulateSecondPerson simLook=$simLookingAtScreen conf=$conf"
        )

        if (!wasActive && prefs.vibrateOnPeep) {
            try {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
                    ?.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 55L, 65L, 85L), -1))
            } catch (_: Throwable) {
            }
        }

        val mode = prefs.reactionMode
        val enablePrivacy = mode == ReactionMode.PRIVACY_AND_ALERT || mode == ReactionMode.PRIVACY_ONLY
        val showAlert = mode == ReactionMode.PRIVACY_AND_ALERT || mode == ReactionMode.ALERT_ONLY
        if (enablePrivacy) {
            SamsungPrivacyController.enableHardwarePrivacy(this, prefs.privacyStrength, prefs) {
                updateStatusUi()
            }
        }
        if (showAlert) {
            GazeNotificationManager.showPeepAlert(
                context = this,
                faceCount = totalVisible.coerceAtLeast(2),
                privacyDisplayEnabled = enablePrivacy || SamsungPrivacyController.isPrivacyDisplayActive(this),
                isTest = true,
                confidencePercent = conf
            )
        }
        updateStatusUi()
    }

    private fun clearTestPeep(updateUi: Boolean) {
        if (peepActive || prefs.autoEnabledPrivacy) {
            Log.i(TAG, "AI test peep cleared")
        }
        peepActive = false
        SamsungPrivacyController.disableHardwarePrivacyIfOwned(this, prefs) {
            if (updateUi) updateStatusUi()
        }
        GazeNotificationManager.cancelPeepAlert(this)
        if (updateUi) {
            updateStatusUi()
        }
    }

    private fun updateStatusUi() {
        val simCount = if (simulateSecondPerson) 1 else 0
        val simIgnored = if (simulateSecondPerson && !simLookingAtScreen) 1 else 0
        val totalIgnored = aiIgnoredFaces + simIgnored
        val totalPeepers = currentTotalPeepers()
        val conf = if (aiActivePeepers > 0) aiMaxConfidence else if (totalPeepers > 0) 94 else 18

        val (bannerBg, bannerLabel) = when {
            cooldownPending -> {
                val leftSec = ((cooldownDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0L) + 99L) / 100L / 10.0
                0xFFD97706.toInt() to "Clear • Auto-off in ${"%.1f".format(leftSec)}s"
            }
            peepActive -> {
                val suffix = if (prefs.reactionMode == ReactionMode.ALERT_ONLY) {
                    "Live Alert Active"
                } else {
                    "Privacy Display ON"
                }
                0xFFDC2626.toInt() to "PEEP DETECTED ($conf% gaze) • $suffix"
            }
            triggerPending -> {
                0xFFD97706.toInt() to "Confirming AI gaze ($conf%)..."
            }
            totalIgnored > 0 -> {
                0xFF047857.toInt() to "SAFE • $totalIgnored onlooker ignored (not looking)"
            }
            else -> {
                0xFF1F2937.toInt() to "SAFE • AI Watching ($realFaceCount real face${if (realFaceCount == 1) "" else "s"})"
            }
        }
        islandBanner.text = bannerLabel
        islandBanner.background = GradientDrawable().apply {
            setColor(bannerBg)
            cornerRadius = dp(20).toFloat()
        }

        val hwActive = SamsungPrivacyController.isPrivacyDisplayActive(this) || prefs.autoEnabledPrivacy
        countsText.text =
            "Real: $realFaceCount • Sim: +$simCount • Peepers: $totalPeepers • Ignored: $totalIgnored"
        detailText.text =
            "Privacy Display: ${if (hwActive) "ON" else "OFF"} • ${prefs.aiSensitivity.label}" +
                if (lastInferenceMs > 0L) " (${lastInferenceMs}ms/frame)" else ""

        simButton.text = if (simulateSecondPerson) {
            "Remove Simulated 2nd Person"
        } else {
            "Add Simulated 2nd Person (+1 Face)"
        }
        simButton.background = GradientDrawable().apply {
            setColor(if (simulateSecondPerson) getColor(R.color.status_alert) else getColor(R.color.accent))
            cornerRadius = dp(24).toFloat()
        }

        simGazeButton.visibility = if (simulateSecondPerson) View.VISIBLE else View.GONE
        simGazeButton.text = if (simLookingAtScreen) {
            "Simulated Gaze: Looking at Screen (94%)"
        } else {
            "Simulated Gaze: Looking Away (18% — AI Ignores)"
        }
    }

    private fun closeCameraSync() {
        sessionGen++
        val handler = workerHandler
        if (handler != null) {
            handler.post { closeCameraInternal() }
        } else {
            closeCameraInternal()
        }
    }

    private fun closeCameraInternal() {
        try {
            captureSession?.close()
        } catch (_: Throwable) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Throwable) {
        }
        cameraDevice = null
        try {
            aiImageReader?.close()
        } catch (_: Throwable) {
        }
        aiImageReader = null
        try {
            previewSurface?.release()
        } catch (_: Throwable) {
        }
        previewSurface = null
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    private class FaceOverlayView(context: Context) : View(context) {
        private var aiFaces: List<AiFaceResult> = emptyList()
        private var simulatedEnabled = false
        private var simLookingAtScreen = true
        private var scaleX = 1f
        private var scaleY = 1f

        private val ownerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = 0xFF22C55E.toInt()
        }
        private val peeperStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = 0xFFEF4444.toInt()
        }
        private val ignoredStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = 0xFFF59E0B.toInt()
        }
        private val simStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = 0xFFEF4444.toInt()
            pathEffect = DashPathEffect(floatArrayOf(18f, 12f), 0f)
        }
        private val simFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x26EF4444
        }
        private val irisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFF38BDF8.toInt()
        }
        private val gazeRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            strokeCap = Paint.Cap.ROUND
            color = 0xFF38BDF8.toInt()
        }
        private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xCC111827.toInt()
        }
        private val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

        fun setCropScale(scaleX: Float, scaleY: Float) {
            this.scaleX = scaleX
            this.scaleY = scaleY
            invalidate()
        }

        fun setAiFaces(faces: List<AiFaceResult>) {
            this.aiFaces = faces
            invalidate()
        }

        fun setSimulatedState(enabled: Boolean, lookingAtScreen: Boolean) {
            this.simulatedEnabled = enabled
            this.simLookingAtScreen = lookingAtScreen
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val vw = width.toFloat()
            val vh = height.toFloat()
            if (vw <= 0f || vh <= 0f) return

            for (face in aiFaces) {
                val rect = mapNormRect(face.boundsNorm, vw, vh)
                val distTag = if (face.has3dPose) " • ${face.distanceCm.toInt()}cm" else ""
                val (stroke, badgeColor, label) = when (face.verdict) {
                    OnlookerVerdict.OWNER -> Triple(
                        ownerStroke,
                        0xFF16A34A.toInt(),
                        "You$distTag • Yaw ${face.yawDeg.toInt()}°"
                    )
                    OnlookerVerdict.PEEPING -> Triple(
                        peeperStroke,
                        0xFFDC2626.toInt(),
                        "PEEPING ${(face.peepScore * 100).toInt()}%$distTag"
                    )
                    OnlookerVerdict.LOOKING_AWAY -> Triple(
                        ignoredStroke,
                        0xFFD97706.toInt(),
                        "Away (${face.gazeErrorDeg.toInt()}°)$distTag"
                    )
                    OnlookerVerdict.EYES_CLOSED -> Triple(
                        ignoredStroke,
                        0xFFD97706.toInt(),
                        "Eyes closed$distTag • Ignored"
                    )
                    OnlookerVerdict.TOO_FAR -> Triple(
                        ignoredStroke,
                        0xFFD97706.toInt(),
                        if (face.has3dPose) {
                            "Too far (${face.distanceCm.toInt()}cm) • Ignored"
                        } else {
                            "Too far • Ignored"
                        }
                    )
                }

                canvas.drawRoundRect(rect, 28f, 28f, stroke)
                drawIris(canvas, face.leftIrisNorm, vw, vh)
                drawIris(canvas, face.rightIrisNorm, vw, vh)
                drawGazeRay(canvas, face, rect, vw, vh)
                drawTag(canvas, label, rect.left, (rect.top - 10f).coerceAtLeast(46f), badgeColor)
            }

            if (simulatedEnabled) {
                val simBox = RectF(vw * 0.52f, vh * 0.14f, vw * 0.90f, vh * 0.48f)
                val color = if (simLookingAtScreen) 0xFFEF4444.toInt() else 0xFFF59E0B.toInt()
                simStroke.color = color
                simFill.color = if (simLookingAtScreen) 0x26EF4444 else 0x22F59E0B
                canvas.drawRoundRect(simBox, 28f, 28f, simFill)
                canvas.drawRoundRect(simBox, 28f, 28f, simStroke)

                // Draw simulated eyes & gaze pupils to visualize look direction.
                val eyeY = simBox.top + simBox.height() * 0.40f
                val leftEyeX = simBox.left + simBox.width() * 0.34f
                val rightEyeX = simBox.left + simBox.width() * 0.66f
                val pupilOffsetX = if (simLookingAtScreen) -4f else 18f
                val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 4f
                    this.color = color
                }
                canvas.drawCircle(leftEyeX, eyeY, 18f, eyePaint)
                canvas.drawCircle(rightEyeX, eyeY, 18f, eyePaint)
                canvas.drawCircle(leftEyeX + pupilOffsetX, eyeY, 7f, irisPaint)
                canvas.drawCircle(rightEyeX + pupilOffsetX, eyeY, 7f, irisPaint)

                val tagText = if (simLookingAtScreen) "Sim Peep • 94% Gaze" else "Sim Away • 18% Ignored"
                val tagBg = if (simLookingAtScreen) 0xFFDC2626.toInt() else 0xFFD97706.toInt()
                drawTag(canvas, tagText, simBox.left, (simBox.top - 10f).coerceAtLeast(46f), tagBg)
            }
        }

        private fun mapNormRect(n: RectF, vw: Float, vh: Float): RectF {
            val cx = vw / 2f
            val cy = vh / 2f
            fun mx(u: Float) = (cx + (u * vw - cx) * scaleX).coerceIn(8f, vw - 8f)
            fun my(v: Float) = (cy + (v * vh - cy) * scaleY).coerceIn(8f, vh - 8f)
            return RectF(mx(n.left), my(n.top), mx(n.right), my(n.bottom))
        }

        private fun drawIris(canvas: Canvas, iris: PointF?, vw: Float, vh: Float) {
            if (iris == null) return
            val cx = vw / 2f
            val cy = vh / 2f
            val x = cx + (iris.x * vw - cx) * scaleX
            val y = cy + (iris.y * vh - cy) * scaleY
            canvas.drawCircle(x, y, 7f, irisPaint)
        }

        private fun drawGazeRay(canvas: Canvas, face: AiFaceResult, rect: RectF, vw: Float, vh: Float) {
            val l = face.leftIrisNorm
            val r = face.rightIrisNorm
            val startX: Float
            val startY: Float
            if (l != null && r != null) {
                val cx = vw / 2f
                val cy = vh / 2f
                startX = cx + (((l.x + r.x) * 0.5f) * vw - cx) * scaleX
                startY = cy + (((l.y + r.y) * 0.5f) * vh - cy) * scaleY
            } else {
                startX = rect.centerX()
                startY = rect.top + rect.height() * 0.38f
            }
            val endX = startX + face.gazeVecX * 140f
            val endY = startY - face.gazeVecY * 140f
            gazeRayPaint.color = when (face.verdict) {
                OnlookerVerdict.PEEPING -> 0xFFEF4444.toInt()
                OnlookerVerdict.OWNER -> 0xFF38BDF8.toInt()
                else -> 0xFFF59E0B.toInt()
            }
            canvas.drawLine(startX, startY, endX, endY, gazeRayPaint)
            canvas.drawCircle(endX, endY, 8f, gazeRayPaint)
        }

        private fun drawTag(canvas: Canvas, text: String, x: Float, baselineY: Float, badgeColor: Int) {
            val padX = 16f
            val textW = labelText.measureText(text)
            val left = x.coerceIn(8f, (width - textW - padX * 2f - 8f).coerceAtLeast(8f))
            val box = RectF(left, baselineY - 36f, left + textW + padX * 2f, baselineY + 10f)
            labelBg.color = badgeColor
            canvas.drawRoundRect(box, 14f, 14f, labelBg)
            canvas.drawText(text, left + padX, baselineY - 4f, labelText)
        }
    }

    companion object {
        private const val TAG = "CameraTestActivity"
    }
}
