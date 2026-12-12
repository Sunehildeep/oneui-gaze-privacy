package com.oneui.gazeprivacy

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GazeCameraMonitor(
    context: Context,
    private val prefs: Prefs,
    private val listener: Listener
) {
    enum class CameraState {
        IDLE,
        OPENING,
        ACTIVE,
        STANDBY,
        EVICTED_RETRYING,
        UNAVAILABLE
    }

    interface Listener {
        fun onGazeAnalysis(
            totalFaces: Int,
            activePeepers: Int,
            ignoredFaces: Int,
            maxPeepConfidence: Int
        )
        fun onCameraStateChanged(state: CameraState, detail: String?)
    }

    private val appContext = context.applicationContext
    private val cameraManager =
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val aiExecutor = Executors.newSingleThreadExecutor()
    private val aiBusy = AtomicBoolean(false)
    @Volatile private var aiAnalyzer: AiGazeAnalyzer? = null

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Volatile private var wantMonitoring = false
    private val sessionGeneration = AtomicInteger(0)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var selectedFaceDetectMode = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
    private var selectedSensorOrientation = 270
    private var selectedFpsRange: Range<Int>? = null

    @Volatile private var lastIspFaces = 0
    @Volatile private var lastAiAnalyzeMs = 0L
    private var burstFramesSeen = 0

    private var lastOutTotal = -1
    private var lastOutPeepers = -1
    private var lastOutIgnored = -1
    private var lastOutConf = -1

    private val retryRunnable = Runnable {
        val gen = sessionGeneration.get()
        if (wantMonitoring) {
            openCameraInternal(gen)
        }
    }

    private val burstDoneRunnable: Runnable = object : Runnable {
        override fun run() {
            val gen = sessionGeneration.get()
            if (!wantMonitoring) return
            val profile = prefs.scanProfile
            if (profile == ScanProfile.CONTINUOUS) return
            if (lastIspFaces < 2 && lastOutPeepers <= 0) {
                enterStandby(gen)
            } else {
                workerHandler?.postDelayed(this, BURST_WINDOW_MS)
            }
        }
    }

    fun startMonitoring() {
        if (wantMonitoring) return
        ensureWorker()
        wantMonitoring = true
        val gen = sessionGeneration.incrementAndGet()
        workerHandler?.post {
            if (!wantMonitoring || gen != sessionGeneration.get()) {
                return@post
            }
            if (cameraDevice != null) {
                return@post
            }
            openCameraInternal(gen)
        }
    }

    fun stopMonitoring() {
        val wasMonitoring = wantMonitoring
        wantMonitoring = false
        sessionGeneration.incrementAndGet()
        if (!wasMonitoring && cameraDevice == null) {
            return
        }
        workerHandler?.post {
            workerHandler?.removeCallbacks(retryRunnable)
            workerHandler?.removeCallbacks(burstDoneRunnable)
            closeCameraInternal()
            resetOutputs()
            notifyGaze(0, 0, 0, 0)
            notifyState(CameraState.IDLE, null)
        }
    }

    fun refreshPolicy() {
        workerHandler?.post {
            val gen = sessionGeneration.get()
            if (!wantMonitoring) return@post
            workerHandler?.removeCallbacks(burstDoneRunnable)
            val profile = prefs.scanProfile
            if (profile != ScanProfile.CONTINUOUS && cameraDevice != null) {
                workerHandler?.postDelayed(burstDoneRunnable, BURST_WINDOW_MS)
            } else if (profile == ScanProfile.CONTINUOUS && cameraDevice == null) {
                workerHandler?.removeCallbacks(retryRunnable)
                openCameraInternal(gen)
            }
        }
    }

    fun destroy() {
        wantMonitoring = false
        sessionGeneration.incrementAndGet()
        workerHandler?.post {
            workerHandler?.removeCallbacks(retryRunnable)
            workerHandler?.removeCallbacks(burstDoneRunnable)
            closeCameraInternal()
            aiExecutor.execute {
                aiAnalyzer?.close()
                aiAnalyzer = null
            }
            aiExecutor.shutdown()
            workerThread?.quitSafely()
            workerThread = null
            workerHandler = null
        }
    }

    private fun ensureWorker() {
        if (workerThread == null) {
            workerThread = HandlerThread("GazeCameraMonitor").apply { start() }
            workerHandler = Handler(workerThread!!.looper)
        }
    }

    private fun ensureAiAnalyzer() {
        if (aiAnalyzer == null && prefs.aiSensitivity != AiSensitivity.FAST_ISP) {
            aiExecutor.execute {
                if (aiAnalyzer == null) {
                    aiAnalyzer = AiGazeAnalyzer(appContext)
                }
            }
        }
    }

    private fun openCameraInternal(gen: Int) {
        val handler = workerHandler ?: return
        if (!wantMonitoring || gen != sessionGeneration.get()) return
        handler.removeCallbacks(retryRunnable)
        handler.removeCallbacks(burstDoneRunnable)
        closeCameraInternal()

        if (appContext.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            notifyState(CameraState.UNAVAILABLE, "Camera permission required")
            return
        }

        val cameraId = findFrontCameraId()
        if (cameraId == null) {
            notifyState(CameraState.UNAVAILABLE, "Front camera with face detection unavailable")
            return
        }

        ensureAiAnalyzer()
        resetOutputs()
        notifyState(CameraState.OPENING, "Opening front sensor")

        try {
            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (!wantMonitoring || gen != sessionGeneration.get()) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                        createFaceDetectSession(camera, gen)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                        if (wantMonitoring && gen == sessionGeneration.get()) {
                            resetOutputs()
                            notifyGaze(0, 0, 0, 0)
                            notifyState(CameraState.EVICTED_RETRYING, "Yielded camera to another app")
                            scheduleRetry()
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (cameraDevice === camera) cameraDevice = null
                        if (wantMonitoring && gen == sessionGeneration.get()) {
                            resetOutputs()
                            notifyGaze(0, 0, 0, 0)
                            val msg = if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) {
                                "Front camera busy; retrying"
                            } else {
                                "Camera error $error; retrying"
                            }
                            notifyState(CameraState.EVICTED_RETRYING, msg)
                            scheduleRetry()
                        }
                    }
                },
                handler
            )
        } catch (se: SecurityException) {
            Log.e(TAG, "Camera permission rejected", se)
            notifyState(CameraState.UNAVAILABLE, "Camera access blocked")
        } catch (cae: CameraAccessException) {
            Log.e(TAG, "Failed to open front camera", cae)
            notifyState(CameraState.EVICTED_RETRYING, "Camera unavailable; retrying")
            scheduleRetry()
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected camera open failure", t)
            notifyState(CameraState.EVICTED_RETRYING, "Retrying camera")
            scheduleRetry()
        }
    }

    private fun findFrontCameraId(): String? {
        return try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_FRONT) continue

                val modes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                    ?: continue
                val bestMode = when {
                    modes.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL) ->
                        CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
                    modes.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) ->
                        CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
                    else -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
                }
                if (bestMode == CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) continue

                selectedFaceDetectMode = bestMode
                selectedSensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
                selectedFpsRange = chooseLowestFpsRange(
                    chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                )
                return id
            }
            null
        } catch (t: Throwable) {
            Log.e(TAG, "Error querying camera characteristics", t)
            null
        }
    }

    private fun createFaceDetectSession(camera: CameraDevice, gen: Int) {
        val handler = workerHandler ?: return
        try {
            val chars = cameraManager.getCameraCharacteristics(camera.id)
            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuvSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)
            val targetSize = chooseSmallestSuitableSize(yuvSizes)

            imageReader?.close()
            imageReader = ImageReader.newInstance(
                targetSize.width,
                targetSize.height,
                ImageFormat.YUV_420_888,
                3
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val sensitivity = prefs.aiSensitivity
                    val ispCount = lastIspFaces
                    val now = SystemClock.elapsedRealtime()
                    val shouldAnalyzeAi =
                        wantMonitoring &&
                            gen == sessionGeneration.get() &&
                            sensitivity != AiSensitivity.FAST_ISP &&
                            ispCount >= 2 &&
                            now - lastAiAnalyzeMs >= AI_INTERVAL_MS &&
                            !aiBusy.get()

                    if (!shouldAnalyzeAi) {
                        try {
                            reader.acquireLatestImage()?.close()
                        } catch (_: Throwable) {
                        }
                        return@setOnImageAvailableListener
                    }

                    val image = try {
                        reader.acquireLatestImage()
                    } catch (_: Throwable) {
                        null
                    } ?: return@setOnImageAvailableListener

                    if (!aiBusy.compareAndSet(false, true)) {
                        image.close()
                        return@setOnImageAvailableListener
                    }

                    lastAiAnalyzeMs = now
                    aiExecutor.execute {
                        try {
                            val analyzer = aiAnalyzer ?: AiGazeAnalyzer(appContext).also { aiAnalyzer = it }
                            if (!analyzer.isReady()) {
                                val fallbackPeepers = (lastIspFaces - 1).coerceAtLeast(0)
                                notifyGazeIfChanged(lastIspFaces, fallbackPeepers, 0, if (fallbackPeepers > 0) 75 else 0)
                                return@execute
                            }
                            val res = analyzer.analyzeImage(image, selectedSensorOrientation, sensitivity)
                            if (res != null && wantMonitoring && gen == sessionGeneration.get()) {
                                val conf = (res.maxPeepScore * 100f).toInt().coerceIn(0, 100)
                                val facesTotal = maxOf(res.faces.size, lastIspFaces)
                                notifyGazeIfChanged(facesTotal, res.activePeepers, res.ignoredFaces, conf)
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "AI gaze analysis skipped frame", t)
                        } finally {
                            try {
                                image.close()
                            } catch (_: Throwable) {
                            }
                            aiBusy.set(false)
                        }
                    }
                }, handler)
            }

            val surface = imageReader!!.surface
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!wantMonitoring || gen != sessionGeneration.get()) {
                            session.close()
                            return
                        }
                        captureSession = session
                        burstFramesSeen = 0
                        try {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, selectedFaceDetectMode)
                                selectedFpsRange?.let {
                                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                                }
                            }
                            session.setRepeatingRequest(
                                req.build(),
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        session: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult
                                    ) {
                                        if (!wantMonitoring || gen != sessionGeneration.get()) return
                                        val faces = result.get(CaptureResult.STATISTICS_FACES)
                                        val ispCount = faces?.size ?: 0
                                        if (ispCount != lastIspFaces) {
                                            if (lastOutTotal < 0) {
                                                Log.i(TAG, "First face detection result: ispCount=$ispCount")
                                            }
                                            lastIspFaces = ispCount
                                            if (prefs.aiSensitivity == AiSensitivity.FAST_ISP) {
                                                val peepers = (ispCount - 1).coerceAtLeast(0)
                                                notifyGazeIfChanged(ispCount, peepers, 0, if (peepers > 0) 100 else 0)
                                            } else if (ispCount < 2) {
                                                // Stage-1 gate: alone or zero faces -> zero AI inference needed.
                                                notifyGazeIfChanged(ispCount, 0, 0, 0)
                                            }
                                        }
                                        burstFramesSeen++
                                        if (prefs.scanProfile != ScanProfile.CONTINUOUS &&
                                            burstFramesSeen >= 3 &&
                                            ispCount < 2 &&
                                            lastOutPeepers <= 0
                                        ) {
                                            enterStandby(gen)
                                        }
                                    }
                                },
                                handler
                            )
                            val modeTag = if (prefs.aiSensitivity == AiSensitivity.FAST_ISP) "ISP" else "Hybrid AI"
                            notifyState(CameraState.ACTIVE, "$modeTag (${targetSize.width}x${targetSize.height})")
                            val profile = prefs.scanProfile
                            if (profile != ScanProfile.CONTINUOUS) {
                                handler.postDelayed(burstDoneRunnable, BURST_WINDOW_MS)
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "Repeating request failed", t)
                            if (wantMonitoring && gen == sessionGeneration.get()) {
                                notifyState(CameraState.EVICTED_RETRYING, "Capture error; retrying")
                                scheduleRetry()
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        session.close()
                        if (wantMonitoring && gen == sessionGeneration.get()) {
                            notifyState(CameraState.EVICTED_RETRYING, "Session configure failed; retrying")
                            scheduleRetry()
                        }
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed creating capture session", t)
            if (wantMonitoring && gen == sessionGeneration.get()) {
                notifyState(CameraState.EVICTED_RETRYING, "Session setup failed; retrying")
                scheduleRetry()
            }
        }
    }

    private fun enterStandby(gen: Int) {
        if (!wantMonitoring || gen != sessionGeneration.get() || cameraDevice == null) return
        val profile = prefs.scanProfile
        if (profile == ScanProfile.CONTINUOUS) return
        workerHandler?.removeCallbacks(burstDoneRunnable)
        closeCameraInternal()
        notifyState(CameraState.STANDBY, "Battery standby (${profile.label})")
        workerHandler?.removeCallbacks(retryRunnable)
        workerHandler?.postDelayed(retryRunnable, profile.intervalMs)
    }

    private fun chooseSmallestSuitableSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(320, 240)
        val sorted = sizes.sortedBy { it.width.toLong() * it.height.toLong() }
        return sorted.firstOrNull { it.width >= 320 && it.height >= 240 } ?: sorted.first()
    }

    private fun chooseLowestFpsRange(ranges: Array<Range<Int>>?): Range<Int>? {
        if (ranges.isNullOrEmpty()) return null
        return ranges.minWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
    }

    private fun scheduleRetry() {
        closeCameraInternal()
        workerHandler?.removeCallbacks(retryRunnable)
        workerHandler?.removeCallbacks(burstDoneRunnable)
        workerHandler?.postDelayed(retryRunnable, RETRY_DELAY_MS)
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
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null
        lastIspFaces = 0
    }

    private fun resetOutputs() {
        lastIspFaces = 0
        lastOutTotal = -1
        lastOutPeepers = -1
        lastOutIgnored = -1
        lastOutConf = -1
    }

    private fun notifyGazeIfChanged(totalFaces: Int, activePeepers: Int, ignoredFaces: Int, maxConf: Int) {
        if (totalFaces == lastOutTotal &&
            activePeepers == lastOutPeepers &&
            ignoredFaces == lastOutIgnored &&
            absDiff(maxConf, lastOutConf) < 5
        ) {
            return
        }
        lastOutTotal = totalFaces
        lastOutPeepers = activePeepers
        lastOutIgnored = ignoredFaces
        lastOutConf = maxConf
        notifyGaze(totalFaces, activePeepers, ignoredFaces, maxConf)
    }

    private fun absDiff(a: Int, b: Int): Int = if (a > b) a - b else b - a

    private fun notifyGaze(totalFaces: Int, activePeepers: Int, ignoredFaces: Int, maxConf: Int) {
        mainHandler.post { listener.onGazeAnalysis(totalFaces, activePeepers, ignoredFaces, maxConf) }
    }

    private fun notifyState(state: CameraState, detail: String?) {
        if (state == CameraState.ACTIVE ||
            state == CameraState.STANDBY ||
            state == CameraState.EVICTED_RETRYING ||
            state == CameraState.IDLE
        ) {
            Log.i(TAG, "Camera state=$state detail=${detail ?: ""}")
        }
        mainHandler.post { listener.onCameraStateChanged(state, detail) }
    }

    companion object {
        private const val TAG = "GazeCameraMonitor"
        private const val RETRY_DELAY_MS = 3500L
        private const val BURST_WINDOW_MS = 650L
        private const val AI_INTERVAL_MS = 180L
    }
}
