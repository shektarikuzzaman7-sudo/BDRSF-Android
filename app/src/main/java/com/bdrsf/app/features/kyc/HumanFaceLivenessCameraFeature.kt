package com.bdrsf.app.features.kyc

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.LifecycleOwner
import com.bdrsf.app.bridge.AndroidBridge
import com.bdrsf.app.bridge.WebBridgeContract.Actions
import com.bdrsf.app.bridge.WebBridgeContract.BridgeResponse
import com.bdrsf.app.bridge.WebBridgeContract.Status
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * BDRSF KYC Face Liveness & Biometric Verification Camera Feature.
 *
 * - ML Kit ব্যবহার করা হয় শুধুমাত্র 2D Face Detection, Landmark-ভিত্তিক Canonical Alignment এবং Pose/Quality যাচাইয়ের জন্য।
 * - প্রকৃত Biometric Embedding Matching এবং Presentation Attack Detection (PAD) এর জন্য
 *   পরীক্ষিত Model/Provider সংযুক্ত করতে হবে।
 * - চূড়ান্ত KYC অনুমোদন সার্ভারের Verification Policy অনুযায়ী হবে।
 */
class HumanFaceLivenessCameraFeature(
    private val activity: Activity,
    private val rootContainer: ViewGroup,
    private val bridge: AndroidBridge,
    private val webView: WebView,
    private val referenceCroppedFaceProvider: () -> String,
    private val embeddingProvider: BiometricEmbeddingProvider? = null,
    private val padEvaluator: PresentationAttackEvaluator? = null,
    private val cosineSimilarityThreshold: Float = DEFAULT_COSINE_THRESHOLD,
    private val minPadConfidence: Float = DEFAULT_MIN_PAD_CONFIDENCE,
    private val alignedInputSize: Int = DEFAULT_ALIGNED_INPUT_SIZE,
    private val expectedEmbeddingDimension: Int? = null
) {

    data class TemporalFrameSample(
        val elapsedRealtimeMs: Long,
        val trackingId: Int,
        val segmentId: Int,
        val yaw: Float,
        val pitch: Float,
        val roll: Float,
        val normalizedMotionRatePerSec: Float,
        val leftEyeOpenProb: Float?,
        val rightEyeOpenProb: Float?,
        val poseAndLandmarksValid: Boolean,
        val eyeStateAvailable: Boolean,
        val eyesOpen: Boolean
    )

    data class BlinkTransitionEvent(
        val elapsedRealtimeMs: Long,
        val trackingId: Int,
        val segmentId: Int,
        val transition: String // "CLOSED_CONFIRMED" বা "OPEN_AFTER_CLOSED"
    )

    data class PadEvaluationInput(
        val liveBitmap: Bitmap,
        val frameSamples: List<TemporalFrameSample>,
        val blinkEvents: List<BlinkTransitionEvent>,
        val samplingDurationMs: Long,
        val meanNormalizedMotionRatePerSec: Float,
        val blinkConfirmed: Boolean,
        val poseDelta: Float
    )

    data class EmbeddingOutput(
        val modelId: String,
        val modelVersion: String,
        val vector: FloatArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false
            other as EmbeddingOutput
            return modelId == other.modelId &&
                modelVersion == other.modelVersion &&
                vector.contentEquals(other.vector)
        }

        override fun hashCode(): Int {
            var result = modelId.hashCode()
            result = 31 * result + modelVersion.hashCode()
            result = 31 * result + vector.contentHashCode()
            return result
        }
    }

    fun interface BiometricEmbeddingProvider {
        fun computeEmbedding(alignedFaceBitmap: Bitmap): EmbeddingOutput?
    }

    fun interface PresentationAttackEvaluator {
        fun evaluateLiveness(input: PadEvaluationInput): PadResult
    }

    data class PadResult(
        val isLiveHuman: Boolean,
        val confidence: Float?,
        val reason: String,
        val modelId: String,
        val modelVersion: String
    )

    enum class VerificationStageStatus {
        FACE_CAPTURED,
        FACE_QUALITY_PASSED,
        LIVENESS_PASSED,
        BIOMETRIC_MATCH_PASSED,
        VERIFICATION_FAILED
    }

    private enum class BlinkState {
        WAITING_FOR_OPEN,
        OPEN_CONFIRMED,
        CLOSED_CONFIRMED,
        OPEN_AFTER_CLOSED
    }

    private data class QualityMetrics(
        val passed: Boolean,
        val brightnessMean: Double,
        val laplacianVariance: Double,
        val landmarkCompletenessScore: Double,
        val reason: String
    )

    private data class DetectorLifecycleState(
        val detector: FaceDetector,
        var pendingCloseWhenIdle: Boolean = false,
        var activeMlKitTaskCount: Int = 0,
        var mlKitTasksIdleFuture: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
    )

    companion object {
        const val RC_CAMERA = 2103
        private const val REQUIRED_STABLE_FRAMES = 6
        private const val MIN_TEMPORAL_SAMPLES = 6
        private const val MIN_SAMPLING_DURATION_MS = 900L
        private const val MAX_FRAME_GAP_MS = 1_500L
        private const val MAX_TEMPORAL_SAMPLES = 60
        private const val REQUIRED_BLINK_PHASE_FRAMES = 2
        private const val CAMERA_SESSION_TIMEOUT_MS = 20_000L
        private const val BIOMETRIC_PROCESSING_TIMEOUT_MS = 25_000L
        private const val DETECTOR_SERIAL_TIMEOUT_MS = 3_000L
        private const val DETECTOR_SHUTDOWN_DRAIN_MS = 2_500L
        private const val MIN_EYE_OPEN_PROB = 0.55f
        private const val EYE_OPEN_CONFIRM_THRESHOLD = 0.65f
        private const val EYE_CLOSED_CONFIRM_THRESHOLD = 0.25f
        private const val MAX_POSE_ANGLE_DEG = 15f
        private const val DEFAULT_COSINE_THRESHOLD = 0.65f
        private const val DEFAULT_MIN_PAD_CONFIDENCE = 0.50f
        private const val DEFAULT_ALIGNED_INPUT_SIZE = 224
        private const val MAX_ALIGNED_INPUT_SIZE = 512
        private const val MIN_ALIGNED_INPUT_SIZE = 64
        private const val MAX_BASE64_CHARS = 8_000_000
        private const val MAX_DOC_IMAGE_DIM = 2048
        private const val MIN_BRIGHTNESS = 45.0
        private const val MAX_BRIGHTNESS = 225.0
        private const val MIN_LAPLACIAN_VARIANCE = 35.0
        private const val MIN_LANDMARK_COMPLETENESS = 0.65

        private const val CANONICAL_EYE_MID_X_RATIO = 0.50f
        private const val CANONICAL_EYE_MID_Y_RATIO = 0.38f
        private const val CANONICAL_INTER_EYE_DIST_RATIO = 0.34f
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val detectorLock = ReentrantLock()
    private var detectorTailFuture: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
    private var activeDetectorState: DetectorLifecycleState? = null
    private val retiringDetectorStates = ArrayList<DetectorLifecycleState>(2)

    private var cameraExecutor: ExecutorService = createExecutor()

    private var cameraProvider: ProcessCameraProvider? = null
    private var previewView: PreviewView? = null
    private var previewUseCase: Preview? = null
    private var imageCaptureUseCase: ImageCapture? = null
    private var analysisUseCase: ImageAnalysis? = null
    @Suppress("unused")
    private var boundCamera: Camera? = null
    private var overlayLayout: FrameLayout? = null
    private var hudView: Face2dLandmarkHudView? = null

    private var activeCallback: String? = null
    private var pendingPermissionCallback: String? = null
    private var awaitingCameraPermission = false

    private val isCapturing = AtomicBoolean(false)
    private val finalCallbackSent = AtomicBoolean(false)
    private val processingCancelled = AtomicBoolean(false)

    private var samplingSegmentId = 1
    private var stableFrames = 0
    private var trackedFaceId: Int? = null
    private var lastAnySampleElapsedMs: Long? = null

    private var firstValidSampleElapsedMs: Long? = null
    private var lastValidSampleElapsedMs: Long? = null
    private var lastValidCenterX: Float? = null
    private var lastValidCenterY: Float? = null
    private var validMotionNormDeltaSum = 0.0
    private var validMotionDtSecSum = 0.0

    private var minYawSeen: Float? = null
    private var maxYawSeen: Float? = null

    private var blinkState = BlinkState.WAITING_FOR_OPEN
    private var consecutiveOpenFrames = 0
    private var consecutiveClosedFrames = 0
    private var blinkConfirmed = false
    private val blinkEvents = ArrayList<BlinkTransitionEvent>(12)
    private val temporalSamples = ArrayList<TemporalFrameSample>(MAX_TEMPORAL_SAMPLES)

    private var cameraTimeoutRunnable: Runnable? = null
    private var processingTimeoutRunnable: Runnable? = null

    @Volatile
    private var destroyed = false

    @Volatile
    var isScanningActive: Boolean = false
        private set

    private fun createExecutor(): ExecutorService = Executors.newSingleThreadExecutor()

    private fun createFaceDetector(): FaceDetector {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.22f)
            .enableTracking()
            .build()
        return FaceDetection.getClient(options)
    }

    private fun getOrCreateActiveDetectorLocked(): DetectorLifecycleState {
        val existing = activeDetectorState
        if (existing != null && !existing.pendingCloseWhenIdle) {
            return existing
        }
        val created = DetectorLifecycleState(
            detector = createFaceDetector(),
            pendingCloseWhenIdle = false,
            activeMlKitTaskCount = 0,
            mlKitTasksIdleFuture = CompletableFuture.completedFuture(Unit)
        )
        activeDetectorState = created
        return created
    }

    private fun closeStateIfIdleLocked(state: DetectorLifecycleState) {
        if (state.pendingCloseWhenIdle && state.activeMlKitTaskCount == 0) {
            try {
                state.detector.close()
            } catch (_: Exception) {
            }
            if (activeDetectorState === state) {
                activeDetectorState = null
            }
            retiringDetectorStates.remove(state)
        }
    }

    private fun retireAllDetectorStatesLocked(): List<CompletableFuture<Unit>> {
        val idleFutures = ArrayList<CompletableFuture<Unit>>(2)
        activeDetectorState?.let { current ->
            current.pendingCloseWhenIdle = true
            if (current.activeMlKitTaskCount > 0 && current.mlKitTasksIdleFuture.isDone) {
                current.mlKitTasksIdleFuture = CompletableFuture<Unit>()
            }
            if (!retiringDetectorStates.contains(current)) {
                retiringDetectorStates.add(current)
            }
            closeStateIfIdleLocked(current)
            if (current.activeMlKitTaskCount > 0) {
                idleFutures.add(current.mlKitTasksIdleFuture)
            }
        }
        for (state in retiringDetectorStates.toList()) {
            state.pendingCloseWhenIdle = true
            closeStateIfIdleLocked(state)
            if (state.activeMlKitTaskCount > 0) {
                idleFutures.add(state.mlKitTasksIdleFuture)
            }
        }
        return idleFutures
    }

    private fun validateRuntimeConfig(): String? {
        if (!cosineSimilarityThreshold.isFinite() ||
            cosineSimilarityThreshold < -1f ||
            cosineSimilarityThreshold > 1f
        ) {
            return "Cosine similarity threshold মান বৈধ নয়।"
        }
        if (!minPadConfidence.isFinite() ||
            minPadConfidence < 0f ||
            minPadConfidence > 1f
        ) {
            return "PAD confidence threshold মান বৈধ নয়।"
        }
        if (alignedInputSize < MIN_ALIGNED_INPUT_SIZE || alignedInputSize > MAX_ALIGNED_INPUT_SIZE) {
            return "Aligned face input size সীমার বাইরে।"
        }
        val expectedDim = expectedEmbeddingDimension
        if (expectedDim != null && expectedDim <= 0) {
            return "Expected embedding dimension ধনাত্মক হতে হবে।"
        }
        return null
    }

    private fun ensureSessionResourcesReady() {
        if (cameraExecutor.isShutdown || cameraExecutor.isTerminated) {
            cameraExecutor = createExecutor()
        }
        detectorLock.withLock {
            // পুরোনো pending shutdown বাতিল না করে নতুন/সক্রিয় detector নিশ্চিত করা হয়
            getOrCreateActiveDetectorLocked()
        }
    }

    fun startCamera(callback: String?) {
        destroyed = false

        val configError = validateRuntimeConfig()
        if (configError != null) {
            finalCallbackSent.set(false)
            dispatchFailure(
                reasonCode = "INVALID_BIOMETRIC_CONFIG",
                message = configError,
                callback = callback
            )
            return
        }

        ensureSessionResourcesReady()

        val hasPermission = ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            pendingPermissionCallback = callback
            awaitingCameraPermission = true
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.CAMERA), RC_CAMERA)
            return
        }

        if (isScanningActive) return

        mainHandler.post {
            if (destroyed || isScanningActive) return@post
            resetSessionState(callback)
            buildCameraUi()
            armCameraSessionTimeout(callback)
            bindFrontCamera()
        }
    }

    fun onCameraPermissionResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode != RC_CAMERA) return
        val cb = pendingPermissionCallback ?: activeCallback
        pendingPermissionCallback = null
        awaitingCameraPermission = false

        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            finalCallbackSent.set(false)
            dispatchFailure(
                reasonCode = "CAMERA_PERMISSION_DENIED",
                message = "ক্যামেরা ব্যবহারের অনুমতি দেওয়া হয়নি।",
                callback = cb
            )
            return
        }

        if (!destroyed && !isScanningActive) {
            startCamera(cb)
        }
    }

    private fun resetSessionState(callback: String?) {
        isScanningActive = true
        isCapturing.set(false)
        finalCallbackSent.set(false)
        processingCancelled.set(false)
        samplingSegmentId = 1
        resetTrackingAndBlink(clearTrackedId = true, incrementSegment = false)
        activeCallback = callback
    }

    private fun resetValidSamplingWindow(incrementSegment: Boolean) {
        if (incrementSegment) {
            samplingSegmentId++
        }
        stableFrames = 0
        firstValidSampleElapsedMs = null
        lastValidSampleElapsedMs = null
        lastValidCenterX = null
        lastValidCenterY = null
        validMotionNormDeltaSum = 0.0
        validMotionDtSecSum = 0.0
        minYawSeen = null
        maxYawSeen = null
    }

    private fun resetTrackingAndBlink(clearTrackedId: Boolean, incrementSegment: Boolean = true) {
        if (clearTrackedId) {
            trackedFaceId = null
        }
        lastAnySampleElapsedMs = null
        resetValidSamplingWindow(incrementSegment = incrementSegment)
        blinkState = BlinkState.WAITING_FOR_OPEN
        consecutiveOpenFrames = 0
        consecutiveClosedFrames = 0
        blinkConfirmed = false
        blinkEvents.clear()
        temporalSamples.clear()
    }

    private fun updateBlinkState(trackingId: Int, nowElapsedMs: Long, leftEye: Float?, rightEye: Float?) {
        if (leftEye == null || rightEye == null || !leftEye.isFinite() || !rightEye.isFinite()) {
            consecutiveOpenFrames = 0
            consecutiveClosedFrames = 0
            return
        }
        val bothOpen = leftEye >= EYE_OPEN_CONFIRM_THRESHOLD && rightEye >= EYE_OPEN_CONFIRM_THRESHOLD
        val bothClosed = leftEye <= EYE_CLOSED_CONFIRM_THRESHOLD && rightEye <= EYE_CLOSED_CONFIRM_THRESHOLD

        if (bothOpen) {
            consecutiveOpenFrames++
            consecutiveClosedFrames = 0
        } else if (bothClosed) {
            consecutiveClosedFrames++
            consecutiveOpenFrames = 0
        } else {
            consecutiveOpenFrames = 0
            consecutiveClosedFrames = 0
        }

        when (blinkState) {
            BlinkState.WAITING_FOR_OPEN -> {
                if (consecutiveOpenFrames >= REQUIRED_BLINK_PHASE_FRAMES) {
                    blinkState = BlinkState.OPEN_CONFIRMED
                }
            }
            BlinkState.OPEN_CONFIRMED -> {
                if (consecutiveClosedFrames >= REQUIRED_BLINK_PHASE_FRAMES) {
                    blinkState = BlinkState.CLOSED_CONFIRMED
                    blinkEvents.add(
                        BlinkTransitionEvent(nowElapsedMs, trackingId, samplingSegmentId, "CLOSED_CONFIRMED")
                    )
                }
            }
            BlinkState.CLOSED_CONFIRMED -> {
                if (consecutiveOpenFrames >= REQUIRED_BLINK_PHASE_FRAMES) {
                    blinkState = BlinkState.OPEN_AFTER_CLOSED
                    blinkConfirmed = true
                    blinkEvents.add(
                        BlinkTransitionEvent(nowElapsedMs, trackingId, samplingSegmentId, "OPEN_AFTER_CLOSED")
                    )
                }
            }
            BlinkState.OPEN_AFTER_CLOSED -> {
                if (consecutiveClosedFrames >= REQUIRED_BLINK_PHASE_FRAMES) {
                    blinkState = BlinkState.CLOSED_CONFIRMED
                    blinkEvents.add(
                        BlinkTransitionEvent(nowElapsedMs, trackingId, samplingSegmentId, "CLOSED_CONFIRMED")
                    )
                }
            }
        }
    }

    private fun armCameraSessionTimeout(callback: String?) {
        clearCameraSessionTimeout()
        val runnable = Runnable {
            if (finalCallbackSent.get() || !isScanningActive) return@Runnable
            stopScanner(isCancelled = false, emitCancelCallback = false)
            dispatchFailure(
                reasonCode = "CAMERA_SESSION_TIMEOUT",
                message = "নির্ধারিত সময়ের মধ্যে বৈধ ফেস ক্যাপচার সম্পন্ন হয়নি।",
                callback = callback
            )
        }
        cameraTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, CAMERA_SESSION_TIMEOUT_MS)
    }

    private fun clearCameraSessionTimeout() {
        cameraTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        cameraTimeoutRunnable = null
    }

    private fun armProcessingTimeout(callback: String?) {
        clearProcessingTimeout()
        val runnable = Runnable {
            if (finalCallbackSent.get()) return@Runnable
            processingCancelled.set(true)
            dispatchFailure(
                reasonCode = "BIOMETRIC_PROCESSING_TIMEOUT",
                message = "বায়োমেট্রিক যাচাই প্রক্রিয়া নির্ধারিত সময়ের মধ্যে সম্পন্ন হয়নি।",
                callback = callback
            )
        }
        processingTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, BIOMETRIC_PROCESSING_TIMEOUT_MS)
    }

    private fun clearProcessingTimeout() {
        processingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        processingTimeoutRunnable = null
    }

    private fun clearAllTimeouts() {
        clearCameraSessionTimeout()
        clearProcessingTimeout()
    }

    private fun buildCameraUi() {
        val density = activity.resources.displayMetrics.density
        overlayLayout?.let { rootContainer.removeView(it) }

        overlayLayout = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }

        previewView = PreviewView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        overlayLayout?.addView(previewView)

        hudView = Face2dLandmarkHudView(activity)
        overlayLayout?.addView(hudView)

        val closeBtn = TextView(activity).apply {
            text = "✕ বাতিল"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(
                (14 * density).toInt(),
                (8 * density).toInt(),
                (14 * density).toInt(),
                (8 * density).toInt()
            )
            setBackgroundColor(Color.parseColor("#88000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                topMargin = (34 * density).toInt()
                leftMargin = (18 * density).toInt()
            }
            setOnClickListener { stopScanner(isCancelled = true, emitCancelCallback = true) }
        }
        overlayLayout?.addView(closeBtn)

        rootContainer.addView(overlayLayout)
    }

    private fun bindFrontCamera() {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (destroyed || !isScanningActive) return@addListener
            try {
                cameraProvider = future.get()
                setupPipelines()
            } catch (e: Exception) {
                val cb = activeCallback
                stopScanner(isCancelled = false, emitCancelCallback = false)
                dispatchFailure(
                    reasonCode = "CAMERA_BIND_FAILED",
                    message = "ক্যামেরা চালু করা যায়নি: ${e.localizedMessage ?: "অজানা ত্রুটি"}",
                    callback = cb
                )
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    /**
     * ML Kit inference শুরু করার আগেই active operation register করে এবং
     * প্রকৃত Task-এর completion listener-এ release করে।
     */
    private fun <T> runRegisteredMlKitTask(
        state: DetectorLifecycleState,
        taskFactory: (FaceDetector) -> Task<T>
    ): T {
        val registered = detectorLock.withLock {
            if (destroyed || state.pendingCloseWhenIdle) {
                false
            } else {
                if (state.activeMlKitTaskCount == 0 || state.mlKitTasksIdleFuture.isDone) {
                    state.mlKitTasksIdleFuture = CompletableFuture<Unit>()
                }
                state.activeMlKitTaskCount++
                true
            }
        }
        if (!registered) {
            throw IllegalStateException("Detector shutting down before ML Kit task start")
        }

        val task: Task<T>
        try {
            task = taskFactory(state.detector)
        } catch (e: Exception) {
            detectorLock.withLock {
                state.activeMlKitTaskCount = max(0, state.activeMlKitTaskCount - 1)
                if (state.activeMlKitTaskCount == 0) {
                    state.mlKitTasksIdleFuture.complete(Unit)
                    closeStateIfIdleLocked(state)
                }
            }
            throw e
        }

        val taskDone = CompletableFuture<Result<T>>()
        task.addOnCompleteListener { completed ->
            try {
                if (completed.isSuccessful) {
                    taskDone.complete(Result.success(completed.result))
                } else {
                    taskDone.complete(
                        Result.failure(
                            completed.exception ?: IllegalStateException("ML Kit task failed")
                        )
                    )
                }
            } catch (e: Exception) {
                taskDone.complete(Result.failure(e))
            } finally {
                detectorLock.withLock {
                    state.activeMlKitTaskCount = max(0, state.activeMlKitTaskCount - 1)
                    if (state.activeMlKitTaskCount == 0) {
                        state.mlKitTasksIdleFuture.complete(Unit)
                        closeStateIfIdleLocked(state)
                    }
                }
            }
        }

        return try {
            taskDone.get().getOrThrow()
        } catch (e: Exception) {
            throw e
        }
    }

    /**
     * Detector-এর asynchronous কাজগুলো ধারাবাহিকভাবে (serialized) চালায়।
     * prevFuture শেষ হতে timeout হলে বর্তমান কাজ fail-closed হিসেবে Result.failure ফেরত দেয়,
     * কিন্তু myFuture সর্বদা prevFuture-এর প্রকৃত সমাপ্তির পরেই complete হয়—deadlock এড়াতে।
     */
    private fun <T> runSerializedDetectorTask(
        block: (DetectorLifecycleState) -> T
    ): Result<T> {
        val prevFuture: CompletableFuture<Unit>
        val myFuture = CompletableFuture<Unit>()
        val targetState: DetectorLifecycleState

        detectorLock.withLock {
            if (destroyed) {
                myFuture.complete(Unit)
                return Result.failure(IllegalStateException("Feature destroyed"))
            }
            targetState = getOrCreateActiveDetectorLocked()
            prevFuture = detectorTailFuture
            detectorTailFuture = myFuture
        }

        val completeMyFutureAfterPrev: () -> Unit = {
            if (prevFuture.isDone) {
                myFuture.complete(Unit)
            } else {
                prevFuture.whenComplete { _, _ -> myFuture.complete(Unit) }
            }
        }

        return try {
            try {
                prevFuture.get(DETECTOR_SERIAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                completeMyFutureAfterPrev()
                return Result.failure(IllegalStateException("Previous detector task timed out"))
            }

            if (destroyed || targetState.pendingCloseWhenIdle) {
                return Result.failure(IllegalStateException("Detector shutting down"))
            }

            val value = block(targetState)
            Result.success(value)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            completeMyFutureAfterPrev()
        }
    }

    private fun postStopAndFailOnMain(reasonCode: String, message: String, callback: String?) {
        mainHandler.post {
            if (destroyed) return@post
            stopScanner(isCancelled = false, emitCancelCallback = false)
            dispatchFailure(
                reasonCode = reasonCode,
                message = message,
                callback = callback
            )
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun setupPipelines() {
        val provider = cameraProvider ?: run {
            val cb = activeCallback
            stopScanner(isCancelled = false, emitCancelCallback = false)
            dispatchFailure(
                reasonCode = "CAMERA_PROVIDER_UNAVAILABLE",
                message = "ক্যামেরা প্রোভাইডার পাওয়া যায়নি।",
                callback = cb
            )
            return
        }

        val owner = activity as? LifecycleOwner ?: run {
            val cb = activeCallback
            stopScanner(isCancelled = false, emitCancelCallback = false)
            dispatchFailure(
                reasonCode = "LIFECYCLE_OWNER_MISSING",
                message = "Activity LifecycleOwner সমর্থন করে না।",
                callback = cb
            )
            return
        }

        unbindOwnUseCases(provider)

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView?.surfaceProvider)
        }

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .build()

        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()

        analysis.setAnalyzer(cameraExecutor) { proxy ->
            val closed = AtomicBoolean(false)
            fun closeProxyOnce() {
                if (closed.compareAndSet(false, true)) {
                    try {
                        proxy.close()
                    } catch (_: Exception) {
                    }
                }
            }

            try {
                if (!isScanningActive || isCapturing.get() || destroyed) {
                    closeProxyOnce()
                    return@setAnalyzer
                }
                val mediaImage = proxy.image
                if (mediaImage == null) {
                    closeProxyOnce()
                    return@setAnalyzer
                }

                val rot = proxy.imageInfo.rotationDegrees
                val frameW = if (rot == 90 || rot == 270) proxy.height else proxy.width
                val frameH = if (rot == 90 || rot == 270) proxy.width else proxy.height
                val nowElapsed = SystemClock.elapsedRealtime()

                val input = InputImage.fromMediaImage(mediaImage, rot)
                val detectionResult = runSerializedDetectorTask { state ->
                    runRegisteredMlKitTask(state) { detector -> detector.process(input) }
                }

                detectionResult.onFailure {
                    resetTrackingAndBlink(clearTrackedId = true, incrementSegment = true)
                    closeProxyOnce()
                    return@setAnalyzer
                }

                val faces = detectionResult.getOrThrow()
                closeProxyOnce()

                if (!isScanningActive || isCapturing.get() || destroyed) return@setAnalyzer

                if (faces.isEmpty()) {
                    resetTrackingAndBlink(clearTrackedId = true, incrementSegment = true)
                    hudView?.updateOverlay(
                        face = null,
                        imgW = frameW,
                        imgH = frameH,
                        guide = "ফ্রেমের ভেতরে আপনার মুখমণ্ডল রাখুন",
                        accentColor = Color.parseColor("#38BDF8"),
                        progress = 0f
                    )
                    return@setAnalyzer
                }

                if (faces.size > 1) {
                    val cb = activeCallback
                    isScanningActive = false
                    postStopAndFailOnMain(
                        reasonCode = "MULTIPLE_FACES_DETECTED",
                        message = "একাধিক মুখ শনাক্ত হয়েছে। ফ্রেমে শুধুমাত্র একজন ব্যক্তির মুখ থাকতে হবে।",
                        callback = cb
                    )
                    return@setAnalyzer
                }

                val face = faces[0]
                val currentId = face.trackingId
                if (currentId == null) {
                    resetTrackingAndBlink(clearTrackedId = true, incrementSegment = true)
                    hudView?.updateOverlay(
                        face = face,
                        imgW = frameW,
                        imgH = frameH,
                        guide = "মুখ স্থিরভাবে ফ্রেমে ধরুন...",
                        accentColor = Color.parseColor("#FACC15"),
                        progress = 0f
                    )
                    return@setAnalyzer
                }

                if (trackedFaceId != null && currentId != trackedFaceId) {
                    resetTrackingAndBlink(clearTrackedId = false, incrementSegment = true)
                }
                trackedFaceId = currentId

                val prevAnyTime = lastAnySampleElapsedMs
                if (prevAnyTime != null && nowElapsed - prevAnyTime > MAX_FRAME_GAP_MS) {
                    resetTrackingAndBlink(clearTrackedId = false, incrementSegment = true)
                    trackedFaceId = currentId
                }
                lastAnySampleElapsedMs = nowElapsed

                val leftEye = face.leftEyeOpenProbability
                val rightEye = face.rightEyeOpenProbability
                updateBlinkState(currentId, nowElapsed, leftEye, rightEye)

                val yaw = face.headEulerAngleY
                val pitch = face.headEulerAngleX
                val roll = face.headEulerAngleZ

                val hasEssentialLandmarks =
                    face.getLandmark(FaceLandmark.LEFT_EYE) != null &&
                        face.getLandmark(FaceLandmark.RIGHT_EYE) != null &&
                        face.getLandmark(FaceLandmark.NOSE_BASE) != null

                val poseValid = yaw.isFinite() && pitch.isFinite() && roll.isFinite() &&
                    abs(yaw) <= MAX_POSE_ANGLE_DEG &&
                    abs(pitch) <= MAX_POSE_ANGLE_DEG &&
                    abs(roll) <= MAX_POSE_ANGLE_DEG

                val poseAndLandmarksValid = hasEssentialLandmarks && poseValid
                val eyeStateAvailable = leftEye != null && rightEye != null &&
                    leftEye.isFinite() && rightEye.isFinite()
                val eyesOpen = leftEye?.let { left ->
                    rightEye?.let { right ->
                        left.isFinite() && right.isFinite() &&
                            left >= MIN_EYE_OPEN_PROB && right >= MIN_EYE_OPEN_PROB
                    }
                } ?: false

                val validOpenSample = poseAndLandmarksValid && eyeStateAvailable && eyesOpen

                if (validOpenSample) {
                    val prevValidTime = lastValidSampleElapsedMs
                    if (prevValidTime != null && nowElapsed - prevValidTime > MAX_FRAME_GAP_MS) {
                        resetValidSamplingWindow(incrementSegment = true)
                    }
                }

                val faceScale = max(
                    1f,
                    hypot(face.boundingBox.width().toDouble(), face.boundingBox.height().toDouble()).toFloat()
                )
                val cx = face.boundingBox.exactCenterX()
                val cy = face.boundingBox.exactCenterY()

                var instantMotionRatePerSec = 0f
                if (validOpenSample) {
                    val prevValidX = lastValidCenterX
                    val prevValidY = lastValidCenterY
                    val prevValidTime = lastValidSampleElapsedMs
                    if (prevValidX != null && prevValidY != null && prevValidTime != null && nowElapsed > prevValidTime) {
                        val deltaMs = nowElapsed - prevValidTime
                        if (deltaMs <= MAX_FRAME_GAP_MS) {
                            val dtSec = deltaMs.toDouble() / 1000.0
                            val rawDelta = hypot((cx - prevValidX).toDouble(), (cy - prevValidY).toDouble())
                            val normDelta = rawDelta / faceScale.toDouble()
                            instantMotionRatePerSec = (normDelta / dtSec).toFloat()
                            validMotionNormDeltaSum += normDelta
                            validMotionDtSecSum += dtSec
                        }
                    }
                    lastValidCenterX = cx
                    lastValidCenterY = cy
                    if (firstValidSampleElapsedMs == null) {
                        firstValidSampleElapsedMs = nowElapsed
                    }
                    lastValidSampleElapsedMs = nowElapsed
                }

                if (temporalSamples.size >= MAX_TEMPORAL_SAMPLES) {
                    temporalSamples.removeAt(0)
                }
                temporalSamples.add(
                    TemporalFrameSample(
                        elapsedRealtimeMs = nowElapsed,
                        trackingId = currentId,
                        segmentId = samplingSegmentId,
                        yaw = yaw,
                        pitch = pitch,
                        roll = roll,
                        normalizedMotionRatePerSec = instantMotionRatePerSec,
                        leftEyeOpenProb = leftEye,
                        rightEyeOpenProb = rightEye,
                        poseAndLandmarksValid = poseAndLandmarksValid,
                        eyeStateAvailable = eyeStateAvailable,
                        eyesOpen = eyesOpen
                    )
                )

                if (!validOpenSample) {
                    stableFrames = 0
                    hudView?.updateOverlay(
                        face = face,
                        imgW = frameW,
                        imgH = frameH,
                        guide = "মুখ সোজা রাখুন এবং দুই চোখ স্পষ্টভাবে খোলা রাখুন",
                        accentColor = Color.parseColor("#FACC15"),
                        progress = 0f
                    )
                    return@setAnalyzer
                }

                minYawSeen = minYawSeen?.let { min(it, yaw) } ?: yaw
                maxYawSeen = maxYawSeen?.let { max(it, yaw) } ?: yaw

                stableFrames++
                val firstValidMs = firstValidSampleElapsedMs ?: nowElapsed
                val lastValidMs = lastValidSampleElapsedMs ?: nowElapsed
                val validSamplingDuration = (lastValidMs - firstValidMs).coerceAtLeast(0L)

                val frameProgress = stableFrames.toFloat() / REQUIRED_STABLE_FRAMES
                val timeProgress = validSamplingDuration.toFloat() / MIN_SAMPLING_DURATION_MS
                val progress = min(frameProgress, timeProgress).coerceIn(0f, 1f)

                hudView?.updateOverlay(
                    face = face,
                    imgW = frameW,
                    imgH = frameH,
                    guide = "ফেস যাচাই হচ্ছে (${(progress * 100).roundToInt()}%)...",
                    accentColor = Color.parseColor("#00E676"),
                    progress = progress
                )

                if (stableFrames >= REQUIRED_STABLE_FRAMES &&
                    temporalSamples.size >= MIN_TEMPORAL_SAMPLES &&
                    validSamplingDuration >= MIN_SAMPLING_DURATION_MS &&
                    isCapturing.compareAndSet(false, true)
                ) {
                    val timeWeightedMotionRate = if (validMotionDtSecSum > 0.0) {
                        (validMotionNormDeltaSum / validMotionDtSecSum).toFloat()
                    } else {
                        0f
                    }
                    val poseDelta = if (minYawSeen != null && maxYawSeen != null) maxYawSeen!! - minYawSeen!! else 0f
                    captureHighResMappedFace(
                        meanMotionRate = timeWeightedMotionRate,
                        poseDelta = poseDelta,
                        blinkConfirmedFlag = blinkConfirmed,
                        samplingDurationMs = validSamplingDuration,
                        frameSamples = temporalSamples.toList(),
                        blinkEventList = blinkEvents.toList()
                    )
                }
            } catch (_: Exception) {
                resetTrackingAndBlink(clearTrackedId = true, incrementSegment = true)
                closeProxyOnce()
            }
        }

        try {
            val camera = provider.bindToLifecycle(
                owner,
                CameraSelector.DEFAULT_FRONT_CAMERA,
                preview,
                capture,
                analysis
            )
            previewUseCase = preview
            imageCaptureUseCase = capture
            analysisUseCase = analysis
            boundCamera = camera
        } catch (e: Exception) {
            clearUseCaseReferences()
            val cb = activeCallback
            stopScanner(isCancelled = false, emitCancelCallback = false)
            dispatchFailure(
                reasonCode = "CAMERA_BIND_FAILED",
                message = "ক্যামেরা পাইপলাইন শুরু করা যায়নি: ${e.localizedMessage ?: "অজানা ত্রুটি"}",
                callback = cb
            )
        }
    }

    private fun unbindOwnUseCases(provider: ProcessCameraProvider) {
        val ownCases = listOfNotNull<UseCase>(previewUseCase, imageCaptureUseCase, analysisUseCase)
        if (ownCases.isNotEmpty()) {
            try {
                provider.unbind(*ownCases.toTypedArray())
            } catch (_: Exception) {
            }
        }
        clearUseCaseReferences()
    }

    private fun clearUseCaseReferences() {
        previewUseCase = null
        imageCaptureUseCase = null
        analysisUseCase = null
        boundCamera = null
    }

    private fun captureHighResMappedFace(
        meanMotionRate: Float,
        poseDelta: Float,
        blinkConfirmedFlag: Boolean,
        samplingDurationMs: Long,
        frameSamples: List<TemporalFrameSample>,
        blinkEventList: List<BlinkTransitionEvent>
    ) {
        val cb = activeCallback
        val capture = imageCaptureUseCase ?: run {
            isCapturing.set(false)
            postStopAndFailOnMain(
                reasonCode = "CAPTURE_UNAVAILABLE",
                message = "ক্যামেরা ক্যাপচার পাইপলাইন প্রস্তুত নয়।",
                callback = cb
            )
            return
        }

        val outFile: File
        try {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            outFile = File.createTempFile("BDRSF_KYC_FACE_$ts", ".jpg", activity.cacheDir)
        } catch (e: Exception) {
            isCapturing.set(false)
            postStopAndFailOnMain(
                reasonCode = "TEMP_FILE_CREATE_FAILED",
                message = "অস্থায়ী ছবি ফাইল তৈরি করা যায়নি: ${e.localizedMessage ?: "ত্রুটি"}",
                callback = cb
            )
            return
        }

        try {
            val options = ImageCapture.OutputFileOptions.Builder(outFile).build()
            capture.takePicture(
                options,
                ContextCompat.getMainExecutor(activity),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        clearCameraSessionTimeout()
                        stopScanner(isCancelled = false, emitCancelCallback = false)
                        armProcessingTimeout(cb)
                        processCapturedFace(
                            file = outFile,
                            meanNormalizedMotionRatePerSec = meanMotionRate,
                            poseDelta = poseDelta,
                            blinkConfirmed = blinkConfirmedFlag,
                            samplingDurationMs = samplingDurationMs,
                            frameSamples = frameSamples,
                            blinkEvents = blinkEventList,
                            callback = cb
                        )
                    }

                    override fun onError(exception: ImageCaptureException) {
                        safeDeleteFile(outFile)
                        isCapturing.set(false)
                        stopScanner(isCancelled = false, emitCancelCallback = false)
                        dispatchFailure(
                            reasonCode = "CAMERA_CAPTURE_FAILED",
                            message = "ফেস ক্যাপচার ব্যর্থ হয়েছে: ${exception.localizedMessage ?: "অজানা ত্রুটি"}",
                            callback = cb
                        )
                    }
                }
            )
        } catch (e: Exception) {
            safeDeleteFile(outFile)
            isCapturing.set(false)
            stopScanner(isCancelled = false, emitCancelCallback = false)
            dispatchFailure(
                reasonCode = "TAKE_PICTURE_EXCEPTION",
                message = "ছবি ক্যাপচার শুরু করা যায়নি: ${e.localizedMessage ?: "ত্রুটি"}",
                callback = cb
            )
        }
    }

    private fun submitWorkerTask(tempFile: File, callback: String?, action: () -> Unit) {
        if (destroyed || processingCancelled.get() || cameraExecutor.isShutdown || cameraExecutor.isTerminated) {
            safeDeleteFile(tempFile)
            dispatchFailure(
                reasonCode = "WORKER_UNAVAILABLE",
                message = "ব্যাকগ্রাউন্ড প্রসেসিং ওয়ার্কার সক্রিয় নেই।",
                callback = callback
            )
            return
        }
        try {
            cameraExecutor.execute {
                if (destroyed || processingCancelled.get()) {
                    safeDeleteFile(tempFile)
                    return@execute
                }
                action()
            }
        } catch (_: RejectedExecutionException) {
            safeDeleteFile(tempFile)
            dispatchFailure(
                reasonCode = "WORKER_REJECTED",
                message = "ব্যাকগ্রাউন্ড প্রসেসিং কাজ শুরু করা যায়নি।",
                callback = callback
            )
        }
    }

    private fun isAborted(): Boolean = destroyed || processingCancelled.get() || finalCallbackSent.get()

    private fun processCapturedFace(
        file: File,
        meanNormalizedMotionRatePerSec: Float,
        poseDelta: Float,
        blinkConfirmed: Boolean,
        samplingDurationMs: Long,
        frameSamples: List<TemporalFrameSample>,
        blinkEvents: List<BlinkTransitionEvent>,
        callback: String?
    ) {
        submitWorkerTask(file, callback) {
            var liveBmp: Bitmap? = null
            var alignedLiveBmp: Bitmap? = null
            var docBmp: Bitmap? = null
            var alignedDocBmp: Bitmap? = null

            try {
                if (isAborted()) return@submitWorkerTask

                val docFaceDataUri = referenceCroppedFaceProvider()
                if (docFaceDataUri.isBlank()) {
                    dispatchFailure(
                        reasonCode = "MISSING_REFERENCE_FACE",
                        message = "NID বা Passport-এর রেফারেন্স ফেস পাওয়া যায়নি।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                KycImageUtils.fixExifOrientationInPlace(file)
                if (isAborted()) return@submitWorkerTask

                liveBmp = KycImageUtils.decodeSampledBitmap(file, MAX_DOC_IMAGE_DIM)
                if (liveBmp == null || liveBmp.isRecycled || liveBmp.width < 120 || liveBmp.height < 120) {
                    dispatchFailure(
                        reasonCode = "INVALID_LIVE_IMAGE",
                        message = "ক্যাপচার করা ফেস ইমেজ বৈধ নয় বা রেজোলিউশন খুব কম।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                if (isAborted()) return@submitWorkerTask
                val liveFace = detectSingleValidFace(liveBmp) ?: run {
                    dispatchFailure(
                        reasonCode = "LIVE_FACE_VALIDATION_FAILED",
                        message = "লাইভ ছবিতে একটিমাত্র স্পষ্ট মুখ নিশ্চিত করা যায়নি।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                val capYaw = liveFace.headEulerAngleY
                val capPitch = liveFace.headEulerAngleX
                val capRoll = liveFace.headEulerAngleZ
                if (!capYaw.isFinite() || !capPitch.isFinite() || !capRoll.isFinite() ||
                    abs(capYaw) > MAX_POSE_ANGLE_DEG ||
                    abs(capPitch) > MAX_POSE_ANGLE_DEG ||
                    abs(capRoll) > MAX_POSE_ANGLE_DEG
                ) {
                    dispatchFailure(
                        reasonCode = "CAPTURED_FACE_POSE_INVALID",
                        message = "ক্যাপচার করা হাই-রেজোলিউশন ছবিতে মুখের অবস্থান/কোণ সঠিক নয়।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                val capLeftEye = liveFace.leftEyeOpenProbability
                val capRightEye = liveFace.rightEyeOpenProbability
                val capEyesValid = capLeftEye?.let { left ->
                    capRightEye?.let { right ->
                        left.isFinite() && right.isFinite() &&
                            left >= MIN_EYE_OPEN_PROB && right >= MIN_EYE_OPEN_PROB
                    }
                } ?: false

                if (!capEyesValid) {
                    dispatchFailure(
                        reasonCode = "CAPTURED_FACE_EYES_INVALID",
                        message = "ক্যাপচার করা ছবিতে দুই চোখের অবস্থা স্পষ্ট বা খোলা নয়।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                if (isAborted()) return@submitWorkerTask
                val liveQuality = evaluateFaceQuality(liveBmp, liveFace)
                if (!liveQuality.passed) {
                    dispatchFailure(
                        reasonCode = "FACE_QUALITY_FAILED",
                        message = liveQuality.reason,
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                if (isAborted()) return@submitWorkerTask
                alignedLiveBmp = alignCanonicalFace(liveBmp, liveFace) ?: run {
                    dispatchFailure(
                        reasonCode = "LIVE_FACE_ALIGNMENT_FAILED",
                        message = "লাইভ ফেস canonical alignment সম্পন্ন করা যায়নি।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                val evaluator = padEvaluator
                if (evaluator == null) {
                    dispatchFailure(
                        reasonCode = "LIVENESS_MODEL_NOT_CONFIGURED",
                        message = "Presentation Attack Detection (PAD) মডেল কনফিগার করা নেই।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                if (isAborted()) return@submitWorkerTask
                val padResult = evaluator.evaluateLiveness(
                    PadEvaluationInput(
                        liveBitmap = alignedLiveBmp,
                        frameSamples = frameSamples,
                        blinkEvents = blinkEvents,
                        samplingDurationMs = samplingDurationMs,
                        meanNormalizedMotionRatePerSec = meanNormalizedMotionRatePerSec,
                        blinkConfirmed = blinkConfirmed,
                        poseDelta = poseDelta
                    )
                )
                if (isAborted()) return@submitWorkerTask

                val padConf = padResult.confidence
                val validPadModel = padResult.modelId.isNotBlank() &&
                    padResult.modelVersion.isNotBlank() &&
                    !padResult.modelVersion.equals("UNSPECIFIED", ignoreCase = true)
                val validPadConf = padConf != null &&
                    padConf.isFinite() &&
                    padConf in 0f..1f &&
                    padConf >= minPadConfidence

                if (!validPadModel || !padResult.isLiveHuman || !validPadConf) {
                    dispatchFailure(
                        reasonCode = "LIVENESS_FAILED",
                        message = padResult.reason.ifBlank { "লাইভনেস যাচাই বা PAD মডেল/confidence শর্ত পূরণ হয়নি।" },
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                if (isAborted()) return@submitWorkerTask
                docBmp = decodeReferenceBitmapSafely(docFaceDataUri) ?: run {
                    dispatchFailure(
                        reasonCode = "INVALID_REFERENCE_FACE",
                        message = "রেফারেন্স ডকুমেন্ট ফেস ডিকোড করা যায়নি বা আকার সীমা লঙ্ঘন করেছে।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                if (isAborted()) return@submitWorkerTask
                val docFace = detectSingleValidFace(docBmp) ?: run {
                    dispatchFailure(
                        reasonCode = "DOC_FACE_VALIDATION_FAILED",
                        message = "ডকুমেন্ট ছবিতে একটিমাত্র স্পষ্ট মুখ পাওয়া যায়নি।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                if (isAborted()) return@submitWorkerTask
                val docQuality = evaluateFaceQuality(docBmp, docFace)
                if (!docQuality.passed) {
                    dispatchFailure(
                        reasonCode = "DOC_FACE_QUALITY_FAILED",
                        message = docQuality.reason,
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                if (isAborted()) return@submitWorkerTask
                alignedDocBmp = alignCanonicalFace(docBmp, docFace) ?: run {
                    dispatchFailure(
                        reasonCode = "DOC_FACE_ALIGNMENT_FAILED",
                        message = "ডকুমেন্ট ফেস canonical alignment সম্পন্ন করা যায়নি।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                val provider = embeddingProvider
                if (provider == null) {
                    dispatchFailure(
                        reasonCode = "EMBEDDING_MODEL_NOT_CONFIGURED",
                        message = "Biometric Embedding Model কনফিগার করা নেই।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                if (isAborted()) return@submitWorkerTask
                val liveEmbOut = provider.computeEmbedding(alignedLiveBmp)
                if (isAborted()) return@submitWorkerTask
                val docEmbOut = provider.computeEmbedding(alignedDocBmp)
                if (isAborted()) return@submitWorkerTask

                if (liveEmbOut == null || docEmbOut == null ||
                    liveEmbOut.modelId.isBlank() || docEmbOut.modelId.isBlank() ||
                    liveEmbOut.modelVersion.isBlank() || docEmbOut.modelVersion.isBlank() ||
                    liveEmbOut.modelVersion.equals("UNSPECIFIED", ignoreCase = true) ||
                    docEmbOut.modelVersion.equals("UNSPECIFIED", ignoreCase = true) ||
                    liveEmbOut.modelId != docEmbOut.modelId ||
                    liveEmbOut.modelVersion != docEmbOut.modelVersion
                ) {
                    dispatchFailure(
                        reasonCode = "EMBEDDING_MODEL_MISMATCH",
                        message = "লাইভ ও ডকুমেন্ট ফেসের Embedding Model বা Version বৈধ ও অভিন্ন নয়।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                val liveVec = liveEmbOut.vector
                val docVec = docEmbOut.vector
                if (!isValidNonZeroEmbedding(liveVec) || !isValidNonZeroEmbedding(docVec) ||
                    liveVec.size != docVec.size ||
                    (expectedEmbeddingDimension != null && liveVec.size != expectedEmbeddingDimension)
                ) {
                    dispatchFailure(
                        reasonCode = "EMBEDDING_EXTRACTION_FAILED",
                        message = "বৈধ বায়োমেট্রিক এম্বেডিং ভেক্টর তৈরি করা যায়নি।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                val similarity = computeCosineSimilarity(liveVec, docVec)
                if (!similarity.isFinite() || similarity < cosineSimilarityThreshold) {
                    dispatchFailure(
                        reasonCode = "BIOMETRIC_MISMATCH",
                        message = "ডকুমেন্ট ছবির সাথে লাইভ মুখমণ্ডলের বায়োমেট্রিক মিল পাওয়া যায়নি।",
                        callback = callback
                    )
                    return@submitWorkerTask
                }

                val hdFaceDataUri = KycImageUtils.encodeBitmapToDataUri(alignedLiveBmp, 92)
                val stageTrail = JSONArray(
                    listOf(
                        VerificationStageStatus.FACE_CAPTURED.name,
                        VerificationStageStatus.FACE_QUALITY_PASSED.name,
                        VerificationStageStatus.LIVENESS_PASSED.name,
                        VerificationStageStatus.BIOMETRIC_MATCH_PASSED.name
                    )
                )

                val meta = JSONObject().apply {
                    put("stageStatus", VerificationStageStatus.BIOMETRIC_MATCH_PASSED.name)
                    put("completedStages", stageTrail)
                    put("localPrecheckPassed", true)
                    put("livenessPassed", true)
                    put("biometricMatchPassed", true)
                    put("finalKycDecisionPending", true)
                    put("authoritativeDecision", "SERVER_POLICY_REQUIRED")
                    put("padModelId", padResult.modelId)
                    put("padModelVersion", padResult.modelVersion)
                    put("padReason", padResult.reason)
                    put("padConfidence", padConf.toDouble())
                    put("blinkConfirmed", blinkConfirmed)
                    put("blinkEventCount", blinkEvents.size)
                    put("temporalSampleCount", frameSamples.size)
                    put("samplingDurationMs", samplingDurationMs)
                    put("meanNormalizedMotionRatePerSec", meanNormalizedMotionRatePerSec.toDouble())
                    put("embeddingModelId", liveEmbOut.modelId)
                    put("embeddingModelVersion", liveEmbOut.modelVersion)
                    put("embeddingDimension", liveVec.size)
                    put("cosineSimilarity", similarity.toDouble())
                    put("cosineThreshold", cosineSimilarityThreshold.toDouble())
                    put("quality", JSONObject().apply {
                        put("brightnessMean", liveQuality.brightnessMean)
                        put("laplacianVariance", liveQuality.laplacianVariance)
                        put("landmarkCompletenessScore", liveQuality.landmarkCompletenessScore)
                    })
                    put("pose", JSONObject().apply {
                        put("yaw", capYaw.toDouble())
                        put("pitch", capPitch.toDouble())
                        put("roll", capRoll.toDouble())
                    })
                }

                mainHandler.post {
                    if (isAborted()) return@post
                    if (!finalCallbackSent.compareAndSet(false, true)) return@post
                    clearAllTimeouts()

                    Toast.makeText(
                        activity,
                        "প্রাথমিক বায়োমেট্রিক যাচাই সম্পন্ন; চূড়ান্ত অনুমোদন সার্ভার যাচাইয়ের ওপর নির্ভরশীল",
                        Toast.LENGTH_SHORT
                    ).show()

                    webView.evaluateJavascript(
                        "if(window.handleHdFaceDetected) { window.handleHdFaceDetected(true, ${JSONObject.quote(hdFaceDataUri)}, $meta); }",
                        null
                    )

                    val safeCb = if (callback == "onFaceLivenessResult" || callback == "handleHdFaceDetected") {
                        null
                    } else {
                        callback
                    }
                    bridge.sendResponseToWeb(
                        BridgeResponse(
                            Actions.START_KYC,
                            Status.SUCCESS,
                            data = meta,
                            message = VerificationStageStatus.BIOMETRIC_MATCH_PASSED.name
                        ),
                        safeCb
                    )
                }
            } catch (e: Exception) {
                dispatchFailure(
                    reasonCode = "VERIFICATION_EXCEPTION",
                    message = e.localizedMessage ?: "ফেস ভেরিফিকেশনে ত্রুটি ঘটেছে।",
                    callback = callback
                )
            } finally {
                recycleQuietly(alignedLiveBmp)
                recycleQuietly(alignedDocBmp)
                recycleQuietly(liveBmp)
                recycleQuietly(docBmp)
                safeDeleteFile(file)
            }
        }
    }

    private fun evaluateFaceQuality(bitmap: Bitmap, face: Face): QualityMetrics {
        val box = face.boundingBox
        val left = box.left.coerceAtLeast(0)
        val top = box.top.coerceAtLeast(0)
        val right = box.right.coerceAtMost(bitmap.width)
        val bottom = box.bottom.coerceAtMost(bitmap.height)
        val w = right - left
        val h = bottom - top

        if (w < 96 || h < 96) {
            return QualityMetrics(false, 0.0, 0.0, 0.0, "মুখের আকার খুব ছোট; ক্যামেরার কাছে আসুন।")
        }

        val gridN = 48
        val stepX = max(1, w / gridN)
        val stepY = max(1, h / gridN)
        val rows = ArrayList<DoubleArray>(gridN)

        var sumLuma = 0.0
        var totalSamples = 0
        var y = top
        while (y < bottom && rows.size < gridN) {
            val rowVals = ArrayList<Double>(gridN)
            var x = left
            while (x < right && rowVals.size < gridN) {
                val px = bitmap.getPixel(x, y)
                val luma = 0.299 * Color.red(px) + 0.587 * Color.green(px) + 0.114 * Color.blue(px)
                sumLuma += luma
                rowVals.add(luma)
                totalSamples++
                x += stepX
            }
            if (rowVals.size >= 3) {
                rows.add(rowVals.toDoubleArray())
            }
            y += stepY
        }

        if (totalSamples == 0 || rows.size < 3) {
            return QualityMetrics(false, 0.0, 0.0, 0.0, "মুখের আলো বা স্পষ্টতা যাচাই করা যায়নি।")
        }

        val brightnessMean = sumLuma / totalSamples
        if (brightnessMean < MIN_BRIGHTNESS) {
            return QualityMetrics(false, brightnessMean, 0.0, 0.0, "আলো খুব কম; পর্যাপ্ত আলোতে মুখ রাখুন।")
        }
        if (brightnessMean > MAX_BRIGHTNESS) {
            return QualityMetrics(false, brightnessMean, 0.0, 0.0, "আলো অতিরিক্ত বেশি; সরাসরি আলো এড়িয়ে চলুন।")
        }

        val laplacianVals = ArrayList<Double>(rows.size * rows[0].size)
        var sumLap = 0.0
        for (r in 1 until rows.size - 1) {
            val prevRow = rows[r - 1]
            val curRow = rows[r]
            val nextRow = rows[r + 1]
            val cols = min(min(prevRow.size, curRow.size), nextRow.size)
            for (c in 1 until cols - 1) {
                val lap = -4.0 * curRow[c] + curRow[c - 1] + curRow[c + 1] + prevRow[c] + nextRow[c]
                laplacianVals.add(lap)
                sumLap += lap
            }
        }

        val laplacianVariance = if (laplacianVals.isNotEmpty()) {
            val meanLap = sumLap / laplacianVals.size
            var sqSum = 0.0
            for (v in laplacianVals) {
                val d = v - meanLap
                sqSum += d * d
            }
            sqSum / laplacianVals.size
        } else {
            0.0
        }

        val expectedLandmarks = listOf(
            FaceLandmark.LEFT_EYE,
            FaceLandmark.RIGHT_EYE,
            FaceLandmark.NOSE_BASE,
            FaceLandmark.MOUTH_LEFT,
            FaceLandmark.MOUTH_RIGHT,
            FaceLandmark.MOUTH_BOTTOM
        )
        val presentCount = expectedLandmarks.count { face.getLandmark(it) != null }
        val landmarkCompletenessScore = presentCount.toDouble() / expectedLandmarks.size.toDouble()

        if (landmarkCompletenessScore < MIN_LANDMARK_COMPLETENESS) {
            return QualityMetrics(
                false,
                brightnessMean,
                laplacianVariance,
                landmarkCompletenessScore,
                "মুখের প্রয়োজনীয় ল্যান্ডমার্ক স্পষ্ট নয়; মুখ সম্পূর্ণ দৃশ্যমান রাখুন।"
            )
        }

        if (laplacianVariance < MIN_LAPLACIAN_VARIANCE) {
            return QualityMetrics(
                false,
                brightnessMean,
                laplacianVariance,
                landmarkCompletenessScore,
                "ছবি অস্পষ্ট; ক্যামেরা স্থির রেখে আবার চেষ্টা করুন।"
            )
        }

        return QualityMetrics(true, brightnessMean, laplacianVariance, landmarkCompletenessScore, "OK")
    }

    private fun isValidNonZeroEmbedding(vec: FloatArray?): Boolean {
        if (vec == null || vec.isEmpty()) return false
        var normSq = 0.0
        for (v in vec) {
            if (!v.isFinite()) return false
            val d = v.toDouble()
            normSq += d * d
        }
        return sqrt(normSq) > 1e-6
    }

    private fun detectSingleValidFace(bitmap: Bitmap): Face? {
        val res = runSerializedDetectorTask { state ->
            runRegisteredMlKitTask(state) { detector ->
                detector.process(InputImage.fromBitmap(bitmap, 0))
            }
        }
        val faces = res.getOrNull() ?: return null
        if (faces.size != 1) return null
        val face = faces[0]
        val box = face.boundingBox
        if (box.width() < 80 || box.height() < 80) return null
        if (face.getLandmark(FaceLandmark.LEFT_EYE) == null ||
            face.getLandmark(FaceLandmark.RIGHT_EYE) == null ||
            face.getLandmark(FaceLandmark.NOSE_BASE) == null
        ) {
            return null
        }
        return face
    }

    private fun alignCanonicalFace(source: Bitmap, face: Face): Bitmap? {
        val leftEyeSrc = face.getLandmark(FaceLandmark.LEFT_EYE)?.position ?: return null
        val rightEyeSrc = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position ?: return null

        val box = face.boundingBox
        val padX = (box.width() * 0.35f).roundToInt()
        val padY = (box.height() * 0.40f).roundToInt()

        val cropLeft = (box.left - padX).coerceAtLeast(0)
        val cropTop = (box.top - padY).coerceAtLeast(0)
        val cropRight = (box.right + padX).coerceAtMost(source.width)
        val cropBottom = (box.bottom + padY).coerceAtMost(source.height)

        val cropW = cropRight - cropLeft
        val cropH = cropBottom - cropTop
        if (cropW <= 0 || cropH <= 0) return null

        var regionCrop: Bitmap? = null
        var outBitmap: Bitmap? = null

        return try {
            regionCrop = Bitmap.createBitmap(source, cropLeft, cropTop, cropW, cropH)

            val leftEyeX = (leftEyeSrc.x - cropLeft).toDouble()
            val leftEyeY = (leftEyeSrc.y - cropTop).toDouble()
            val rightEyeX = (rightEyeSrc.x - cropLeft).toDouble()
            val rightEyeY = (rightEyeSrc.y - cropTop).toDouble()

            val dx = rightEyeX - leftEyeX
            val dy = rightEyeY - leftEyeY
            val currentEyeDist = hypot(dx, dy)
            if (currentEyeDist < 12.0) return null

            val midEyeX = (leftEyeX + rightEyeX) / 2.0
            val midEyeY = (leftEyeY + rightEyeY) / 2.0

            val target = alignedInputSize
            val targetMidX = target * CANONICAL_EYE_MID_X_RATIO.toDouble()
            val targetMidY = target * CANONICAL_EYE_MID_Y_RATIO.toDouble()
            val targetEyeDist = target * CANONICAL_INTER_EYE_DIST_RATIO.toDouble()

            val scale = (targetEyeDist / currentEyeDist).coerceIn(0.15, 10.0)
            val angleRad = atan2(dy, dx)
            val cosA = cos(-angleRad)
            val sinA = sin(-angleRad)

            val sx = scale * cosA
            val kx = -scale * sinA
            val ky = scale * sinA
            val sy = scale * cosA

            val tx = targetMidX - (sx * midEyeX + kx * midEyeY)
            val ty = targetMidY - (ky * midEyeX + sy * midEyeY)

            val transform = Matrix().apply {
                setValues(
                    floatArrayOf(
                        sx.toFloat(), kx.toFloat(), tx.toFloat(),
                        ky.toFloat(), sy.toFloat(), ty.toFloat(),
                        0f, 0f, 1f
                    )
                )
            }

            outBitmap = Bitmap.createBitmap(target, target, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(outBitmap)
            canvas.drawColor(Color.BLACK)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            canvas.drawBitmap(regionCrop, transform, paint)

            val result = outBitmap
            outBitmap = null
            result
        } catch (_: Exception) {
            null
        } finally {
            if (regionCrop != null && regionCrop !== source && regionCrop !== outBitmap) {
                recycleQuietly(regionCrop)
            }
            recycleQuietly(outBitmap)
        }
    }

    private fun decodeReferenceBitmapSafely(dataUriOrBase64: String): Bitmap? {
        if (dataUriOrBase64.length > MAX_BASE64_CHARS) return null
        val cleanB64 = dataUriOrBase64.substringAfter("base64,", dataUriOrBase64).trim()
        if (cleanB64.isEmpty() || cleanB64.length > MAX_BASE64_CHARS) return null

        val bytes = try {
            Base64.decode(cleanB64, Base64.DEFAULT)
        } catch (_: Exception) {
            null
        } ?: return null

        if (bytes.isEmpty() || bytes.size > 5_000_000) return null

        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0 ||
            boundsOpts.outWidth > 8192 || boundsOpts.outHeight > 8192
        ) {
            return null
        }

        var sampleSize = 1
        while (boundsOpts.outWidth / sampleSize > MAX_DOC_IMAGE_DIM ||
            boundsOpts.outHeight / sampleSize > MAX_DOC_IMAGE_DIM
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (_: Exception) {
            null
        } ?: return null

        return applyExifOrientationIfPresent(bytes, decoded)
    }

    private fun applyExifOrientationIfPresent(bytes: ByteArray, bitmap: Bitmap): Bitmap {
        val orientation = try {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_UNDEFINED
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_UNDEFINED
        }

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.preScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.preScale(-1f, 1f)
            }
            else -> return bitmap
        }

        return try {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) {
                recycleQuietly(bitmap)
            }
            rotated
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun computeCosineSimilarity(vecA: FloatArray, vecB: FloatArray): Float {
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in vecA.indices) {
            val a = vecA[i].toDouble()
            val b = vecB[i].toDouble()
            dot += a * b
            normA += a * a
            normB += b * b
        }
        val denom = sqrt(normA) * sqrt(normB)
        if (denom <= 1e-9 || !denom.isFinite()) return Float.NaN
        return (dot / denom).toFloat()
    }

    private fun dispatchFailure(reasonCode: String, message: String, callback: String?) {
        mainHandler.post {
            if (destroyed) return@post
            if (!finalCallbackSent.compareAndSet(false, true)) return@post
            clearAllTimeouts()

            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

            val failureData = JSONObject().apply {
                put("stageStatus", VerificationStageStatus.VERIFICATION_FAILED.name)
                put("reasonCode", reasonCode)
                put("livenessPassed", false)
                put("biometricMatchPassed", false)
                put("finalKycDecisionPending", false)
            }

            webView.evaluateJavascript(
                "if(window.handleHdFaceDetected) { window.handleHdFaceDetected(false, '', $failureData); }",
                null
            )

            val safeCb = if (callback == "onFaceLivenessResult" || callback == "handleHdFaceDetected") {
                null
            } else {
                callback
            }
            bridge.sendResponseToWeb(
                BridgeResponse(
                    Actions.START_KYC,
                    Status.ERROR,
                    data = failureData,
                    message = message
                ),
                safeCb
            )
        }
    }

    fun stopScanner(isCancelled: Boolean = false, emitCancelCallback: Boolean = isCancelled) {
        isScanningActive = false
        isCapturing.set(false)
        clearCameraSessionTimeout()

        val hudToStop = hudView
        val overlayToRemove = overlayLayout
        hudView = null
        overlayLayout = null
        previewView = null

        cameraProvider?.let { provider ->
            unbindOwnUseCases(provider)
        }

        val applyUiCleanup = {
            hudToStop?.stopAnimation()
            overlayToRemove?.let { view ->
                try {
                    rootContainer.removeView(view)
                } catch (_: Exception) {
                }
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyUiCleanup()
        } else {
            mainHandler.post(applyUiCleanup)
        }

        val cb = activeCallback
        activeCallback = null

        if (emitCancelCallback && cb != null && finalCallbackSent.compareAndSet(false, true)) {
            processingCancelled.set(true)
            clearAllTimeouts()
            bridge.sendResponseToWeb(
                BridgeResponse(
                    Actions.START_KYC,
                    Status.CANCELLED,
                    message = "Face camera cancelled"
                ),
                cb
            )
        }
    }

    fun destroy() {
        destroyed = true
        processingCancelled.set(true)
        awaitingCameraPermission = false
        pendingPermissionCallback = null
        stopScanner(isCancelled = false, emitCancelCallback = false)
        clearAllTimeouts()

        try {
            cameraExecutor.shutdown()
            if (!cameraExecutor.awaitTermination(DETECTOR_SHUTDOWN_DRAIN_MS, TimeUnit.MILLISECONDS)) {
                cameraExecutor.shutdownNow()
            }
        } catch (_: Exception) {
            try {
                cameraExecutor.shutdownNow()
            } catch (_: Exception) {
            }
        }

        val idleFutures = detectorLock.withLock {
            retireAllDetectorStatesLocked()
        }
        for (future in idleFutures) {
            try {
                future.get(DETECTOR_SHUTDOWN_DRAIN_MS, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                // ML Kit inference শেষ না হলে বন্ধ করা হবে না; activeMlKitTaskCount শূন্য হলে close হবে
            }
        }
    }

    private fun recycleQuietly(bitmap: Bitmap?) {
        try {
            if (bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        } catch (_: Exception) {
        }
    }

    private fun safeDeleteFile(file: File?) {
        try {
            if (file != null && file.exists()) {
                file.delete()
            }
        } catch (_: Exception) {
        }
    }

    private inner class Face2dLandmarkHudView(context: Context) : View(context) {
        private val clearPaint = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
            isAntiAlias = true
        }
        private val shadePaint = Paint().apply {
            color = Color.parseColor("#C8040D0A")
            style = Paint.Style.FILL
        }
        private val ringBgPaint = Paint().apply {
            color = Color.parseColor("#4438BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 6f
            isAntiAlias = true
        }
        private val ringProgressPaint = Paint().apply {
            color = Color.parseColor("#00E676")
            style = Paint.Style.STROKE
            strokeWidth = 10f
            strokeCap = Paint.Cap.ROUND
            isAntiAlias = true
        }
        private val faceBoxPaint = Paint().apply {
            color = Color.parseColor("#8800E676")
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            isAntiAlias = true
        }
        private val landmarkDotPaint = Paint().apply {
            color = Color.parseColor("#FF00E5FF")
            style = Paint.Style.FILL
            isAntiAlias = true
        }
        private val scanBeamPaint = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            isAntiAlias = true
        }
        private val guidePaint = Paint().apply {
            color = Color.WHITE
            textSize = 36f
            textAlign = Paint.Align.CENTER
            isAntiAlias = true
            setShadowLayer(8f, 0f, 0f, Color.BLACK)
        }

        private val ovalBounds = RectF()
        private var guideText = "ফ্রেমের ভেতরে আপনার মুখমণ্ডল রাখুন"
        private var progress = 0f
        private var scanPhase = 0f
        private var animator: ValueAnimator? = null

        private var mappedFaceRect: RectF? = null
        private var mappedLandmarks: List<PointF> = emptyList()

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            val ovalW = w * 0.74f
            val ovalH = ovalW * 1.34f
            val left = (w - ovalW) / 2f
            val top = (h - ovalH) / 2f - 36f
            ovalBounds.set(left, top, left + ovalW, top + ovalH)

            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1800
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    scanPhase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun updateOverlay(
            face: Face?,
            imgW: Int,
            imgH: Int,
            guide: String,
            accentColor: Int,
            progress: Float
        ) {
            this.guideText = guide
            this.progress = progress
            this.ringProgressPaint.color = accentColor

            if (face == null || imgW <= 0 || imgH <= 0 || width <= 0 || height <= 0) {
                mappedFaceRect = null
                mappedLandmarks = emptyList()
            } else {
                val scale = max(width.toFloat() / imgW.toFloat(), height.toFloat() / imgH.toFloat())
                val offsetX = (width - imgW * scale) / 2f
                val offsetY = (height - imgH * scale) / 2f

                fun mapPt(pt: PointF): PointF {
                    val mx = width - (pt.x * scale + offsetX)
                    val my = pt.y * scale + offsetY
                    return PointF(mx, my)
                }

                val b = face.boundingBox
                val p1 = mapPt(PointF(b.left.toFloat(), b.top.toFloat()))
                val p2 = mapPt(PointF(b.right.toFloat(), b.bottom.toFloat()))
                mappedFaceRect = RectF(
                    min(p1.x, p2.x),
                    min(p1.y, p2.y),
                    max(p1.x, p2.x),
                    max(p1.y, p2.y)
                )

                val lPts = mutableListOf<PointF>()
                face.allLandmarks.forEach { lm -> lPts.add(mapPt(lm.position)) }
                mappedLandmarks = lPts
            }
            postInvalidate()
        }

        fun stopAnimation() {
            animator?.cancel()
            animator = null
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()

            canvas.drawRect(0f, 0f, w, h, shadePaint)
            canvas.drawOval(ovalBounds, clearPaint)

            canvas.drawOval(ovalBounds, ringBgPaint)
            if (progress > 0f) {
                canvas.drawArc(ovalBounds, -90f, progress * 360f, false, ringProgressPaint)
            }

            mappedFaceRect?.let { rect ->
                canvas.drawRect(rect, faceBoxPaint)
            }

            for (pt in mappedLandmarks) {
                canvas.drawCircle(pt.x, pt.y, 6.5f, landmarkDotPaint)
            }

            val beamY = ovalBounds.top + (ovalBounds.height() * scanPhase)
            scanBeamPaint.shader = LinearGradient(
                ovalBounds.left, beamY, ovalBounds.right, beamY,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#00E5FF"), Color.TRANSPARENT),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawLine(ovalBounds.left + 20f, beamY, ovalBounds.right - 20f, beamY, scanBeamPaint)

            canvas.drawText(guideText, w / 2f, ovalBounds.bottom + 76f, guidePaint)
        }
    }
}
