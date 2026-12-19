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
import android.graphics.Path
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
import com.google.mlkit.vision.face.FaceContour
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
 * - Multi-step anti-spoofing challenge: Turn Left, Turn Right, Nod Up/Down, Open-Close Mouth, Blink Eyes.
 * - Live HUD with step checklist + tick marks + 3D-style animated head guidance.
 * - Auto high-resolution capture + local persistent storage saving + manual-review fallback.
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
    private val expectedEmbeddingDimension: Int? = null,
    private val allowManualReviewFallback: Boolean = true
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
        val transition: String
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
        MANUAL_REVIEW_REQUIRED,
        VERIFICATION_FAILED
    }

    enum class ChallengeStep(val titleBn: String, val hintBn: String) {
        TURN_LEFT("মাথা বামে ঘোরান", "ধীরে মাথা বাম দিকে ঘোরান"),
        TURN_RIGHT("মাথা ডানে ঘোরান", "ধীরে মাথা ডান দিকে ঘোরান"),
        NOD_UP_DOWN("মাথা উপর-নিচে করুন", "মাথা একবার উপরে ও নিচে নড়ান"),
        OPEN_CLOSE_MOUTH("মুখ হা করে বন্ধ করুন", "মুখ সামান্য খুলে আবার বন্ধ করুন"),
        BLINK_EYES("চোখ মিটমিট করুন", "স্বাভাবিকভাবে চোখ বন্ধ করে খুলুন"),
        HOLD_CENTER("মুখ স্থির রাখুন", "ফ্রেমের মাঝে সোজা তাকিয়ে থাকুন")
    }

    data class ChallengeUiState(
        val steps: List<ChallengeStep>,
        val completedSteps: Set<ChallengeStep>,
        val currentStep: ChallengeStep,
        val currentProgress: Float,
        val guideText: String,
        val accentColor: Int
    )

    private enum class BlinkState {
        WAITING_FOR_OPEN,
        OPEN_CONFIRMED,
        CLOSED_CONFIRMED,
        OPEN_AFTER_CLOSED
    }

    private enum class MouthPhase {
        WAITING_OPEN,
        OPEN_SEEN
    }

    private enum class NodPhase {
        WAITING_UP,
        UP_SEEN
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
        private const val REQUIRED_STABLE_FRAMES = 5
        private const val MIN_TEMPORAL_SAMPLES = 6
        private const val MIN_SAMPLING_DURATION_MS = 700L
        private const val MAX_FRAME_GAP_MS = 1_500L
        private const val MAX_TEMPORAL_SAMPLES = 60
        private const val REQUIRED_BLINK_PHASE_FRAMES = 2
        private const val CAMERA_SESSION_TIMEOUT_MS = 45_000L
        private const val BIOMETRIC_PROCESSING_TIMEOUT_MS = 25_000L
        private const val DETECTOR_SERIAL_TIMEOUT_MS = 3_000L
        private const val DETECTOR_SHUTDOWN_DRAIN_MS = 2_500L
        private const val MIN_EYE_OPEN_PROB = 0.55f
        private const val EYE_OPEN_CONFIRM_THRESHOLD = 0.65f
        private const val EYE_CLOSED_CONFIRM_THRESHOLD = 0.25f
        private const val MAX_POSE_ANGLE_DEG = 16f
        private const val CHALLENGE_YAW_THRESHOLD_DEG = 18f
        private const val CHALLENGE_PITCH_UP_THRESHOLD_DEG = 12f
        private const val CHALLENGE_PITCH_DOWN_THRESHOLD_DEG = -12f
        private const val DEFAULT_COSINE_THRESHOLD = 0.65f
        private const val DEFAULT_MIN_PAD_CONFIDENCE = 0.50f
        private const val DEFAULT_ALIGNED_INPUT_SIZE = 224
        private const val MAX_ALIGNED_INPUT_SIZE = 512
        private const val MIN_ALIGNED_INPUT_SIZE = 64
        private const val MAX_BASE64_CHARS = 8_000_000
        private const val MAX_DOC_IMAGE_DIM = 2048
        private const val MIN_BRIGHTNESS = 40.0
        private const val MAX_BRIGHTNESS = 230.0
        private const val MIN_LAPLACIAN_VARIANCE = 28.0
        private const val MIN_LANDMARK_COMPLETENESS = 0.60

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

    // Challenge state
    private val challengeSteps = ChallengeStep.entries.toList()
    private var currentStepIndex = 0
    private val completedSteps = LinkedHashSet<ChallengeStep>()
    private var nodPhase = NodPhase.WAITING_UP
    private var mouthPhase = MouthPhase.WAITING_OPEN
    private var challengeStartElapsedMs = 0L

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
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.20f)
            .enableTracking()
            .build()
        return FaceDetection.getClient(options)
    }

    private fun getOrCreateActiveDetectorLocked(): DetectorLifecycleState {
        val existing = activeDetectorState
        if (existing != null && !existing.pendingCloseWhenIdle) return existing
        val created = DetectorLifecycleState(detector = createFaceDetector())
        activeDetectorState = created
        return created
    }

    private fun closeStateIfIdleLocked(state: DetectorLifecycleState) {
        if (state.pendingCloseWhenIdle && state.activeMlKitTaskCount == 0) {
            try { state.detector.close() } catch (_: Exception) {}
            if (activeDetectorState === state) activeDetectorState = null
            retiringDetectorStates.remove(state)
        }
    }

    private fun retireAllDetectorStatesLocked(): List<CompletableFuture<Unit>> {
        val idleFutures = ArrayList<CompletableFuture<Unit>>(2)
        activeDetectorState?.let { current ->
            current.pendingCloseWhenIdle = true
            if (current.activeMlKitTaskCount > 0 && current.mlKitTasksIdleFuture.isDone) {
                current.mlKitTasksIdleFuture = CompletableFuture()
            }
            if (!retiringDetectorStates.contains(current)) retiringDetectorStates.add(current)
            closeStateIfIdleLocked(current)
            if (current.activeMlKitTaskCount > 0) idleFutures.add(current.mlKitTasksIdleFuture)
        }
        for (state in retiringDetectorStates.toList()) {
            state.pendingCloseWhenIdle = true
            closeStateIfIdleLocked(state)
            if (state.activeMlKitTaskCount > 0) idleFutures.add(state.mlKitTasksIdleFuture)
        }
        return idleFutures
    }

    private fun validateRuntimeConfig(): String? {
        if (!cosineSimilarityThreshold.isFinite() || cosineSimilarityThreshold < -1f || cosineSimilarityThreshold > 1f) {
            return "Cosine similarity threshold মান বৈধ নয়।"
        }
        if (!minPadConfidence.isFinite() || minPadConfidence < 0f || minPadConfidence > 1f) {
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
        detectorLock.withLock { getOrCreateActiveDetectorLocked() }
    }

    fun startCamera(callback: String?) {
        destroyed = false
        val configError = validateRuntimeConfig()
        if (configError != null) {
            finalCallbackSent.set(false)
            dispatchFailure("INVALID_BIOMETRIC_CONFIG", configError, callback)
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
            dispatchFailure("CAMERA_PERMISSION_DENIED", "ক্যামেরা ব্যবহারের অনুমতি দেওয়া হয়নি।", cb)
            return
        }
        if (!destroyed && !isScanningActive) startCamera(cb)
    }

    private fun resetSessionState(callback: String?) {
        isScanningActive = true
        isCapturing.set(false)
        finalCallbackSent.set(false)
        processingCancelled.set(false)
        currentStepIndex = 0
        completedSteps.clear()
        nodPhase = NodPhase.WAITING_UP
        mouthPhase = MouthPhase.WAITING_OPEN
        challengeStartElapsedMs = SystemClock.elapsedRealtime()
        samplingSegmentId = 1
        resetTrackingAndBlink(clearTrackedId = true, incrementSegment = false)
        activeCallback = callback
    }

    private fun resetValidSamplingWindow(incrementSegment: Boolean) {
        if (incrementSegment) samplingSegmentId++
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
        if (clearTrackedId) trackedFaceId = null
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
            BlinkState.WAITING_FOR_OPEN -> if (consecutiveOpenFrames >= REQUIRED_BLINK_PHASE_FRAMES) blinkState = BlinkState.OPEN_CONFIRMED
            BlinkState.OPEN_CONFIRMED -> if (consecutiveClosedFrames >= REQUIRED_BLINK_PHASE_FRAMES) {
                blinkState = BlinkState.CLOSED_CONFIRMED
                blinkEvents.add(BlinkTransitionEvent(nowElapsedMs, trackingId, samplingSegmentId, "CLOSED_CONFIRMED"))
            }
            BlinkState.CLOSED_CONFIRMED -> if (consecutiveOpenFrames >= REQUIRED_BLINK_PHASE_FRAMES) {
                blinkState = BlinkState.OPEN_AFTER_CLOSED
                blinkConfirmed = true
                blinkEvents.add(BlinkTransitionEvent(nowElapsedMs, trackingId, samplingSegmentId, "OPEN_AFTER_CLOSED"))
            }
            BlinkState.OPEN_AFTER_CLOSED -> if (consecutiveClosedFrames >= REQUIRED_BLINK_PHASE_FRAMES) {
                blinkState = BlinkState.CLOSED_CONFIRMED
                blinkEvents.add(BlinkTransitionEvent(nowElapsedMs, trackingId, samplingSegmentId, "CLOSED_CONFIRMED"))
            }
        }
    }

    private fun computeMouthOpenRatio(face: Face): Float {
        val upper = face.getContour(FaceContour.UPPER_LIP_BOTTOM)?.points
        val lower = face.getContour(FaceContour.LOWER_LIP_TOP)?.points
        if (!upper.isNullOrEmpty() && !lower.isNullOrEmpty()) {
            val upperMidY = upper.map { it.y }.average().toFloat()
            val lowerMidY = lower.map { it.y }.average().toFloat()
            val mouthGap = max(0f, lowerMidY - upperMidY)
            val faceH = max(1f, face.boundingBox.height().toFloat())
            return mouthGap / faceH
        }
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)?.position
        val bottom = face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position
        if (nose != null && bottom != null) {
            val ratio = (bottom.y - nose.y) / max(1f, face.boundingBox.height().toFloat())
            return max(0f, (ratio - 0.24f) * 2.2f)
        }
        return 0f
    }

    private fun evaluateAndAdvanceChallenge(face: Face, yaw: Float, pitch: Float): Pair<ChallengeStep, Float> {
        val current = challengeSteps[currentStepIndex.coerceIn(0, challengeSteps.lastIndex)]
        var stepProgress = 0f

        when (current) {
            ChallengeStep.TURN_LEFT -> {
                stepProgress = (yaw / CHALLENGE_YAW_THRESHOLD_DEG).coerceIn(0f, 1f)
                if (yaw >= CHALLENGE_YAW_THRESHOLD_DEG) completeCurrentStep()
            }
            ChallengeStep.TURN_RIGHT -> {
                stepProgress = (abs(yaw) / CHALLENGE_YAW_THRESHOLD_DEG).coerceIn(0f, 1f)
                if (yaw <= -CHALLENGE_YAW_THRESHOLD_DEG) completeCurrentStep()
            }
            ChallengeStep.NOD_UP_DOWN -> {
                if (pitch >= CHALLENGE_PITCH_UP_THRESHOLD_DEG) {
                    nodPhase = NodPhase.UP_SEEN
                    stepProgress = 0.5f
                } else if (nodPhase == NodPhase.UP_SEEN && pitch <= CHALLENGE_PITCH_DOWN_THRESHOLD_DEG) {
                    completeCurrentStep()
                    stepProgress = 1f
                } else {
                    stepProgress = if (nodPhase == NodPhase.UP_SEEN) 0.65f else 0.2f
                }
            }
            ChallengeStep.OPEN_CLOSE_MOUTH -> {
                val mouthRatio = computeMouthOpenRatio(face)
                if (mouthRatio >= 0.065f) {
                    mouthPhase = MouthPhase.OPEN_SEEN
                    stepProgress = 0.55f
                } else if (mouthPhase == MouthPhase.OPEN_SEEN && mouthRatio < 0.032f) {
                    completeCurrentStep()
                    stepProgress = 1f
                } else {
                    stepProgress = if (mouthPhase == MouthPhase.OPEN_SEEN) 0.75f else (mouthRatio / 0.065f).coerceIn(0f, 0.45f)
                }
            }
            ChallengeStep.BLINK_EYES -> {
                stepProgress = when (blinkState) {
                    BlinkState.WAITING_FOR_OPEN -> 0.15f
                    BlinkState.OPEN_CONFIRMED -> 0.35f
                    BlinkState.CLOSED_CONFIRMED -> 0.7f
                    BlinkState.OPEN_AFTER_CLOSED -> 1f
                }
                if (blinkConfirmed) {
                    completeCurrentStep()
                    stepProgress = 1f
                }
            }
            ChallengeStep.HOLD_CENTER -> {
                stepProgress = (stableFrames.toFloat() / REQUIRED_STABLE_FRAMES).coerceIn(0f, 1f)
            }
        }

        val activeStep = challengeSteps[currentStepIndex.coerceIn(0, challengeSteps.lastIndex)]
        return activeStep to stepProgress
    }

    private fun completeCurrentStep() {
        if (currentStepIndex < challengeSteps.lastIndex) {
            val done = challengeSteps[currentStepIndex]
            completedSteps.add(done)
            currentStepIndex++
            nodPhase = NodPhase.WAITING_UP
            mouthPhase = MouthPhase.WAITING_OPEN
            stableFrames = 0
            hudView?.triggerStepTick(done)
        }
    }

    private fun armCameraSessionTimeout(callback: String?) {
        clearCameraSessionTimeout()
        val runnable = Runnable {
            if (finalCallbackSent.get() || !isScanningActive) return@Runnable
            stopScanner(isCancelled = false, emitCancelCallback = false)
            dispatchFailure("CAMERA_SESSION_TIMEOUT", "নির্ধারিত সময়ের মধ্যে সব ধাপ সম্পন্ন হয়নি। আবার চেষ্টা করুন।", callback)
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
            dispatchFailure("BIOMETRIC_PROCESSING_TIMEOUT", "ছবি সংরক্ষণ ও যাচাই প্রক্রিয়ায় বেশি সময় লাগছে।", callback)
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
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.BLACK)
        }

        previewView = PreviewView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        overlayLayout?.addView(previewView)

        hudView = Face2dLandmarkHudView(activity).apply {
            setChallengeState(
                ChallengeUiState(
                    steps = challengeSteps,
                    completedSteps = emptySet(),
                    currentStep = challengeSteps.first(),
                    currentProgress = 0f,
                    guideText = challengeSteps.first().hintBn,
                    accentColor = Color.parseColor("#38BDF8")
                )
            )
        }
        overlayLayout?.addView(hudView)

        val closeBtn = TextView(activity).apply {
            text = "✕ বাতিল"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
            setBackgroundColor(Color.parseColor("#AA000000"))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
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
                dispatchFailure("CAMERA_BIND_FAILED", "ক্যামেরা চালু করা যায়নি: ${e.localizedMessage ?: "ত্রুটি"}", cb)
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private fun <T> runRegisteredMlKitTask(state: DetectorLifecycleState, taskFactory: (FaceDetector) -> Task<T>): T {
        val registered = detectorLock.withLock {
            if (destroyed || state.pendingCloseWhenIdle) false else {
                if (state.activeMlKitTaskCount == 0 || state.mlKitTasksIdleFuture.isDone) {
                    state.mlKitTasksIdleFuture = CompletableFuture()
                }
                state.activeMlKitTaskCount++
                true
            }
        }
        if (!registered) throw IllegalStateException("Detector shutting down")

        val task = try {
            taskFactory(state.detector)
        } catch (e: Exception) {
            releaseDetectorTask(state)
            throw e
        }

        val done = CompletableFuture<Result<T>>()
        task.addOnCompleteListener { completed ->
            try {
                if (completed.isSuccessful) done.complete(Result.success(completed.result))
                else done.complete(Result.failure(completed.exception ?: IllegalStateException("ML Kit failed")))
            } catch (e: Exception) {
                done.complete(Result.failure(e))
            } finally {
                releaseDetectorTask(state)
            }
        }
        return done.get().getOrThrow()
    }

    private fun releaseDetectorTask(state: DetectorLifecycleState) {
        detectorLock.withLock {
            state.activeMlKitTaskCount = max(0, state.activeMlKitTaskCount - 1)
            if (state.activeMlKitTaskCount == 0) {
                state.mlKitTasksIdleFuture.complete(Unit)
                closeStateIfIdleLocked(state)
            }
        }
    }

    private fun <T> runSerializedDetectorTask(block: (DetectorLifecycleState) -> T): Result<T> {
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

        val finishTail: () -> Unit = {
            if (prevFuture.isDone) myFuture.complete(Unit) else prevFuture.whenComplete { _, _ -> myFuture.complete(Unit) }
            Unit
        }

        return try {
            try {
                prevFuture.get(DETECTOR_SERIAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                finishTail()
                return Result.failure(IllegalStateException("Detector timeout"))
            }
            if (destroyed || targetState.pendingCloseWhenIdle) return Result.failure(IllegalStateException("Detector closing"))
            Result.success(block(targetState))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            finishTail()
        }
    }

    private fun postStopAndFailOnMain(reasonCode: String, message: String, callback: String?) {
        mainHandler.post {
            if (destroyed) return@post
            stopScanner(isCancelled = false, emitCancelCallback = false)
            dispatchFailure(reasonCode, message, callback)
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun setupPipelines() {
        val provider = cameraProvider ?: run {
            postStopAndFailOnMain("CAMERA_PROVIDER_UNAVAILABLE", "ক্যামেরা প্রোভাইডার পাওয়া যায়নি।", activeCallback)
            return
        }
        val owner = activity as? LifecycleOwner ?: run {
            postStopAndFailOnMain("LIFECYCLE_OWNER_MISSING", "LifecycleOwner পাওয়া যায়নি।", activeCallback)
            return
        }

        unbindOwnUseCases(provider)

        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView?.surfaceProvider) }
        val capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
        val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()

        analysis.setAnalyzer(cameraExecutor) { proxy ->
            val closed = AtomicBoolean(false)
            fun closeProxyOnce() {
                if (closed.compareAndSet(false, true)) {
                    try { proxy.close() } catch (_: Exception) {}
                }
            }

            try {
                if (!isScanningActive || isCapturing.get() || destroyed) {
                    closeProxyOnce()
                    return@setAnalyzer
                }
                val mediaImage = proxy.image ?: run {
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
                    val activeStep = challengeSteps[currentStepIndex.coerceIn(0, challengeSteps.lastIndex)]
                    hudView?.updateOverlay(
                        face = null,
                        imgW = frameW,
                        imgH = frameH,
                        guide = "ফ্রেমের ভেতরে মুখ আনুন • ${activeStep.titleBn}",
                        accentColor = Color.parseColor("#38BDF8"),
                        progress = 0f,
                        challengeState = ChallengeUiState(
                            steps = challengeSteps,
                            completedSteps = completedSteps.toSet(),
                            currentStep = activeStep,
                            currentProgress = 0f,
                            guideText = "ফ্রেমের ভেতরে মুখ আনুন",
                            accentColor = Color.parseColor("#38BDF8")
                        )
                    )
                    return@setAnalyzer
                }

                if (faces.size > 1) {
                    val cb = activeCallback
                    isScanningActive = false
                    postStopAndFailOnMain("MULTIPLE_FACES_DETECTED", "একাধিক মুখ শনাক্ত হয়েছে। ফ্রেমে একজন থাকুন।", cb)
                    return@setAnalyzer
                }

                val face = faces[0]
                val currentId = face.trackingId ?: run {
                    resetTrackingAndBlink(clearTrackedId = true, incrementSegment = true)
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

                val (activeStep, stepProgress) = evaluateAndAdvanceChallenge(face, yaw, pitch)

                val hasEssentialLandmarks = face.getLandmark(FaceLandmark.LEFT_EYE) != null &&
                    face.getLandmark(FaceLandmark.RIGHT_EYE) != null &&
                    face.getLandmark(FaceLandmark.NOSE_BASE) != null

                val poseValid = yaw.isFinite() && pitch.isFinite() && roll.isFinite() &&
                    abs(yaw) <= MAX_POSE_ANGLE_DEG &&
                    abs(pitch) <= MAX_POSE_ANGLE_DEG &&
                    abs(roll) <= MAX_POSE_ANGLE_DEG

                val eyeStateAvailable = leftEye != null && rightEye != null && leftEye.isFinite() && rightEye.isFinite()
                val eyesOpen = eyeStateAvailable && leftEye!! >= MIN_EYE_OPEN_PROB && rightEye!! >= MIN_EYE_OPEN_PROB
                val validOpenSample = hasEssentialLandmarks && poseValid && eyeStateAvailable && eyesOpen

                val faceScale = max(1f, hypot(face.boundingBox.width().toDouble(), face.boundingBox.height().toDouble()).toFloat())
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
                            val normDelta = hypot((cx - prevValidX).toDouble(), (cy - prevValidY).toDouble()) / faceScale.toDouble()
                            instantMotionRatePerSec = (normDelta / dtSec).toFloat()
                            validMotionNormDeltaSum += normDelta
                            validMotionDtSecSum += dtSec
                        }
                    }
                    lastValidCenterX = cx
                    lastValidCenterY = cy
                    if (firstValidSampleElapsedMs == null) firstValidSampleElapsedMs = nowElapsed
                    lastValidSampleElapsedMs = nowElapsed
                }

                if (temporalSamples.size >= MAX_TEMPORAL_SAMPLES) temporalSamples.removeAt(0)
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
                        poseAndLandmarksValid = hasEssentialLandmarks && poseValid,
                        eyeStateAvailable = eyeStateAvailable,
                        eyesOpen = eyesOpen
                    )
                )

                val allChallengesDone = activeStep == ChallengeStep.HOLD_CENTER
                if (!allChallengesDone) {
                    stableFrames = 0
                    val uiState = ChallengeUiState(
                        steps = challengeSteps,
                        completedSteps = completedSteps.toSet(),
                        currentStep = activeStep,
                        currentProgress = stepProgress,
                        guideText = activeStep.hintBn,
                        accentColor = Color.parseColor("#FACC15")
                    )
                    hudView?.updateOverlay(face, frameW, frameH, activeStep.hintBn, Color.parseColor("#FACC15"), stepProgress, uiState)
                    return@setAnalyzer
                }

                if (!validOpenSample) {
                    stableFrames = 0
                    val uiState = ChallengeUiState(
                        steps = challengeSteps,
                        completedSteps = completedSteps.toSet(),
                        currentStep = activeStep,
                        currentProgress = 0f,
                        guideText = "সব ধাপ সম্পন্ন! এবার মুখ সোজা ও স্থির রাখুন",
                        accentColor = Color.parseColor("#FACC15")
                    )
                    hudView?.updateOverlay(face, frameW, frameH, uiState.guideText, Color.parseColor("#FACC15"), 0f, uiState)
                    return@setAnalyzer
                }

                minYawSeen = minYawSeen?.let { min(it, yaw) } ?: yaw
                maxYawSeen = maxYawSeen?.let { max(it, yaw) } ?: yaw

                stableFrames++
                val validSamplingDuration = ((lastValidSampleElapsedMs ?: nowElapsed) - (firstValidSampleElapsedMs ?: nowElapsed)).coerceAtLeast(0L)
                val progress = min(
                    stableFrames.toFloat() / REQUIRED_STABLE_FRAMES,
                    validSamplingDuration.toFloat() / MIN_SAMPLING_DURATION_MS
                ).coerceIn(0f, 1f)

                val uiState = ChallengeUiState(
                    steps = challengeSteps,
                    completedSteps = completedSteps.toSet(),
                    currentStep = activeStep,
                    currentProgress = progress,
                    guideText = "অটো হাই-রেজ ক্যাপচার হচ্ছে (${(progress * 100).roundToInt()}%)...",
                    accentColor = Color.parseColor("#00E676")
                )
                hudView?.updateOverlay(face, frameW, frameH, uiState.guideText, Color.parseColor("#00E676"), progress, uiState)

                if (stableFrames >= REQUIRED_STABLE_FRAMES &&
                    temporalSamples.size >= MIN_TEMPORAL_SAMPLES &&
                    validSamplingDuration >= MIN_SAMPLING_DURATION_MS &&
                    isCapturing.compareAndSet(false, true)
                ) {
                    completedSteps.add(ChallengeStep.HOLD_CENTER)
                    val timeWeightedMotionRate = if (validMotionDtSecSum > 0.0) (validMotionNormDeltaSum / validMotionDtSecSum).toFloat() else 0f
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
            val camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, capture, analysis)
            previewUseCase = preview
            imageCaptureUseCase = capture
            analysisUseCase = analysis
            boundCamera = camera
        } catch (e: Exception) {
            clearUseCaseReferences()
            postStopAndFailOnMain("CAMERA_BIND_FAILED", "ক্যামেরা পাইপলাইন শুরু করা যায়নি: ${e.localizedMessage ?: "ত্রুটি"}", activeCallback)
        }
    }

    private fun unbindOwnUseCases(provider: ProcessCameraProvider) {
        val ownCases = listOfNotNull<UseCase>(previewUseCase, imageCaptureUseCase, analysisUseCase)
        if (ownCases.isNotEmpty()) {
            try { provider.unbind(*ownCases.toTypedArray()) } catch (_: Exception) {}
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
            postStopAndFailOnMain("CAPTURE_UNAVAILABLE", "ক্যামেরা ক্যাপচার পাইপলাইন প্রস্তুত নয়।", cb)
            return
        }

        val outFile = try {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            File.createTempFile("BDRSF_KYC_FACE_$ts", ".jpg", activity.cacheDir)
        } catch (e: Exception) {
            isCapturing.set(false)
            postStopAndFailOnMain("TEMP_FILE_CREATE_FAILED", "অস্থায়ী ছবি ফাইল তৈরি করা যায়নি: ${e.localizedMessage ?: "ত্রুটি"}", cb)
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
                        dispatchFailure("CAMERA_CAPTURE_FAILED", "ফেস ক্যাপচার ব্যর্থ হয়েছে।", cb)
                    }
                }
            )
        } catch (_: Exception) {
            safeDeleteFile(outFile)
            isCapturing.set(false)
            stopScanner(isCancelled = false, emitCancelCallback = false)
            dispatchFailure("TAKE_PICTURE_EXCEPTION", "ছবি ক্যাপচার শুরু করা যায়নি।", cb)
        }
    }

    private fun saveHighResToLocalStorage(highResBitmap: Bitmap): File {
        val dir = File(activity.filesDir, "kyc_face_captures").apply { mkdirs() }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val outFile = File(dir, "face_verified_$ts.jpg")
        FileOutputStream(outFile).use { fos ->
            highResBitmap.compress(Bitmap.CompressFormat.JPEG, 95, fos)
            fos.flush()
        }
        return outFile
    }

    private fun submitWorkerTask(tempFile: File, callback: String?, action: () -> Unit) {
        if (destroyed || processingCancelled.get() || cameraExecutor.isShutdown || cameraExecutor.isTerminated) {
            safeDeleteFile(tempFile)
            dispatchFailure("WORKER_UNAVAILABLE", "ব্যাকগ্রাউন্ড প্রসেসিং ওয়ার্কার সক্রিয় নেই।", callback)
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
            dispatchFailure("WORKER_REJECTED", "ব্যাকগ্রাউন্ড প্রসেসিং কাজ শুরু করা যায়নি।", callback)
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

                KycImageUtils.fixExifOrientationInPlace(file)
                if (isAborted()) return@submitWorkerTask

                liveBmp = KycImageUtils.decodeSampledBitmap(file, MAX_DOC_IMAGE_DIM)
                if (liveBmp == null || liveBmp.isRecycled || liveBmp.width < 120 || liveBmp.height < 120) {
                    dispatchFailure("INVALID_LIVE_IMAGE", "ক্যাপচার করা ফেস ইমেজ বৈধ নয়।", callback)
                    return@submitWorkerTask
                }

                val liveFace = detectSingleValidFace(liveBmp) ?: run {
                    dispatchFailure("LIVE_FACE_VALIDATION_FAILED", "লাইভ ছবিতে একটিমাত্র স্পষ্ট মুখ পাওয়া যায়নি।", callback)
                    return@submitWorkerTask
                }

                val capYaw = liveFace.headEulerAngleY
                val capPitch = liveFace.headEulerAngleX
                val capRoll = liveFace.headEulerAngleZ

                val liveQuality = evaluateFaceQuality(liveBmp, liveFace)
                if (!liveQuality.passed && !allowManualReviewFallback) {
                    dispatchFailure("FACE_QUALITY_FAILED", liveQuality.reason, callback)
                    return@submitWorkerTask
                }

                alignedLiveBmp = alignCanonicalFace(liveBmp, liveFace) ?: liveBmp

                val savedLocalFile = saveHighResToLocalStorage(liveBmp)
                val hdFaceDataUri = KycImageUtils.encodeBitmapToDataUri(liveBmp, 92)

                val evaluator = padEvaluator
                val padResult: PadResult
                val livenessPassed: Boolean

                if (evaluator == null) {
                    if (!allowManualReviewFallback) {
                        dispatchFailure("LIVENESS_MODEL_NOT_CONFIGURED", "PAD মডেল কনফিগার করা নেই।", callback)
                        return@submitWorkerTask
                    }
                    padResult = PadResult(
                        isLiveHuman = completedSteps.containsAll(challengeSteps),
                        confidence = null,
                        reason = "Challenge-response সম্পন্ন; ম্যানুয়াল যাচাইয়ের জন্য সংরক্ষিত।",
                        modelId = "CHALLENGE_MANUAL_FALLBACK",
                        modelVersion = "1.0"
                    )
                    livenessPassed = false
                } else {
                    padResult = evaluator.evaluateLiveness(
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
                    val padConf = padResult.confidence
                    livenessPassed = padResult.modelId.isNotBlank() &&
                        padResult.modelVersion.isNotBlank() &&
                        padResult.isLiveHuman &&
                        (padConf == null || (padConf.isFinite() && padConf >= minPadConfidence))
                }

                var biometricMatchPassed = false
                var similarityScore: Float? = null
                var embeddingModelId = "NONE"
                var embeddingModelVersion = "NONE"
                var embeddingDim = 0

                val docFaceDataUri = referenceCroppedFaceProvider()
                val provider = embeddingProvider
                if (provider != null && docFaceDataUri.isNotBlank()) {
                    docBmp = decodeReferenceBitmapSafely(docFaceDataUri)
                    val docFace = docBmp?.let { detectSingleValidFace(it) }
                    alignedDocBmp = if (docBmp != null && docFace != null) alignCanonicalFace(docBmp, docFace) else null
                    if (alignedDocBmp != null) {
                        val liveEmb = provider.computeEmbedding(alignedLiveBmp)
                        val docEmb = provider.computeEmbedding(alignedDocBmp)
                        if (liveEmb != null && docEmb != null &&
                            liveEmb.modelId == docEmb.modelId &&
                            liveEmb.modelVersion == docEmb.modelVersion &&
                            isValidNonZeroEmbedding(liveEmb.vector) &&
                            isValidNonZeroEmbedding(docEmb.vector) &&
                            liveEmb.vector.size == docEmb.vector.size
                        ) {
                            val sim = computeCosineSimilarity(liveEmb.vector, docEmb.vector)
                            embeddingModelId = liveEmb.modelId
                            embeddingModelVersion = liveEmb.modelVersion
                            embeddingDim = liveEmb.vector.size
                            if (sim.isFinite()) {
                                similarityScore = sim
                                biometricMatchPassed = sim >= cosineSimilarityThreshold
                            }
                        }
                    }
                }

                val manualReviewRequired = !(livenessPassed && biometricMatchPassed)
                val stageStatus = if (manualReviewRequired) {
                    VerificationStageStatus.MANUAL_REVIEW_REQUIRED
                } else {
                    VerificationStageStatus.BIOMETRIC_MATCH_PASSED
                }

                val completedChallengesJson = JSONArray(completedSteps.map { it.name })
                val elapsedChallengeMs = (SystemClock.elapsedRealtime() - challengeStartElapsedMs).coerceAtLeast(0L)

                val meta = JSONObject().apply {
                    put("stageStatus", stageStatus.name)
                    put("manualReviewRequired", manualReviewRequired)
                    put("challengeCompleted", true)
                    put("completedChallenges", completedChallengesJson)
                    put("challengeDurationMs", elapsedChallengeMs)
                    put("localStoragePath", savedLocalFile.absolutePath)
                    put("localStorageFileName", savedLocalFile.name)
                    put("imageWidth", liveBmp.width)
                    put("imageHeight", liveBmp.height)
                    put("livenessPassed", livenessPassed)
                    put("biometricMatchPassed", biometricMatchPassed)
                    put("padModelId", padResult.modelId)
                    put("padModelVersion", padResult.modelVersion)
                    put("padReason", padResult.reason)
                    put("blinkConfirmed", blinkConfirmed)
                    put("embeddingModelId", embeddingModelId)
                    put("embeddingModelVersion", embeddingModelVersion)
                    put("embeddingDimension", embeddingDim)
                    similarityScore?.let { put("cosineSimilarity", it.toDouble()) }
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
                        "সব ধাপ সম্পন্ন! হাই-রেজ ছবি লোকাল স্টোরেজে সেভ ও পাঠানো হয়েছে।",
                        Toast.LENGTH_SHORT
                    ).show()

                    webView.evaluateJavascript(
                        "if(window.handleHdFaceDetected) { window.handleHdFaceDetected(true, ${JSONObject.quote(hdFaceDataUri)}, $meta); }",
                        null
                    )

                    val safeCb = if (callback == "onFaceLivenessResult" || callback == "handleHdFaceDetected") null else callback
                    bridge.sendResponseToWeb(
                        BridgeResponse(Actions.START_KYC, Status.SUCCESS, data = meta, message = stageStatus.name),
                        safeCb
                    )
                }
            } catch (e: Exception) {
                dispatchFailure("VERIFICATION_EXCEPTION", e.localizedMessage ?: "ফেস ভেরিফিকেশনে ত্রুটি ঘটেছে।", callback)
            } finally {
                if (alignedLiveBmp !== liveBmp) recycleQuietly(alignedLiveBmp)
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

        if (w < 96 || h < 96) return QualityMetrics(false, 0.0, 0.0, 0.0, "মুখের আকার খুব ছোট।")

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
            if (rowVals.size >= 3) rows.add(rowVals.toDoubleArray())
            y += stepY
        }
        if (totalSamples == 0 || rows.size < 3) return QualityMetrics(false, 0.0, 0.0, 0.0, "আলো যাচাই করা যায়নি।")

        val brightnessMean = sumLuma / totalSamples
        if (brightnessMean < MIN_BRIGHTNESS) return QualityMetrics(false, brightnessMean, 0.0, 0.0, "আলো খুব কম।")
        if (brightnessMean > MAX_BRIGHTNESS) return QualityMetrics(false, brightnessMean, 0.0, 0.0, "আলো অতিরিক্ত বেশি।")

        val lapVals = ArrayList<Double>()
        var sumLap = 0.0
        for (r in 1 until rows.size - 1) {
            val p = rows[r - 1]; val c = rows[r]; val n = rows[r + 1]
            val cols = min(min(p.size, c.size), n.size)
            for (i in 1 until cols - 1) {
                val lap = -4.0 * c[i] + c[i - 1] + c[i + 1] + p[i] + n[i]
                lapVals.add(lap)
                sumLap += lap
            }
        }
        val lapVar = if (lapVals.isNotEmpty()) {
            val meanLap = sumLap / lapVals.size
            lapVals.sumOf { (it - meanLap) * (it - meanLap) } / lapVals.size
        } else 0.0

        val landmarks = listOf(
            FaceLandmark.LEFT_EYE, FaceLandmark.RIGHT_EYE, FaceLandmark.NOSE_BASE,
            FaceLandmark.MOUTH_LEFT, FaceLandmark.MOUTH_RIGHT, FaceLandmark.MOUTH_BOTTOM
        )
        val completeness = landmarks.count { face.getLandmark(it) != null }.toDouble() / landmarks.size
        if (completeness < MIN_LANDMARK_COMPLETENESS) return QualityMetrics(false, brightnessMean, lapVar, completeness, "মুখের ল্যান্ডমার্ক স্পষ্ট নয়।")
        if (lapVar < MIN_LAPLACIAN_VARIANCE) return QualityMetrics(false, brightnessMean, lapVar, completeness, "ছবি অস্পষ্ট।")
        return QualityMetrics(true, brightnessMean, lapVar, completeness, "OK")
    }

    private fun isValidNonZeroEmbedding(vec: FloatArray?): Boolean {
        if (vec == null || vec.isEmpty()) return false
        var normSq = 0.0
        for (v in vec) {
            if (!v.isFinite()) return false
            normSq += v.toDouble() * v.toDouble()
        }
        return sqrt(normSq) > 1e-6
    }

    private fun detectSingleValidFace(bitmap: Bitmap): Face? {
        val res = runSerializedDetectorTask { state ->
            runRegisteredMlKitTask(state) { it.process(InputImage.fromBitmap(bitmap, 0)) }
        }
        val faces = res.getOrNull() ?: return null
        if (faces.size != 1) return null
        val face = faces[0]
        if (face.boundingBox.width() < 80 || face.boundingBox.height() < 80) return null
        if (face.getLandmark(FaceLandmark.LEFT_EYE) == null || face.getLandmark(FaceLandmark.RIGHT_EYE) == null) return null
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
            val lx = (leftEyeSrc.x - cropLeft).toDouble()
            val ly = (leftEyeSrc.y - cropTop).toDouble()
            val rx = (rightEyeSrc.x - cropLeft).toDouble()
            val ry = (rightEyeSrc.y - cropTop).toDouble()
            val dx = rx - lx
            val dy = ry - ly
            val dist = hypot(dx, dy)
            if (dist < 12.0) return null

            val target = alignedInputSize
            val scale = ((target * CANONICAL_INTER_EYE_DIST_RATIO) / dist).coerceIn(0.15, 10.0)
            val angle = atan2(dy, dx)
            val cosA = cos(-angle); val sinA = sin(-angle)
            val sx = scale * cosA; val kx = -scale * sinA; val ky = scale * sinA; val sy = scale * cosA
            val midX = (lx + rx) / 2.0; val midY = (ly + ry) / 2.0
            val tx = target * CANONICAL_EYE_MID_X_RATIO - (sx * midX + kx * midY)
            val ty = target * CANONICAL_EYE_MID_Y_RATIO - (ky * midX + sy * midY)

            val matrix = Matrix().apply {
                setValues(floatArrayOf(sx.toFloat(), kx.toFloat(), tx.toFloat(), ky.toFloat(), sy.toFloat(), ty.toFloat(), 0f, 0f, 1f))
            }
            outBitmap = Bitmap.createBitmap(target, target, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(outBitmap)
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(regionCrop, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            val result = outBitmap
            outBitmap = null
            result
        } catch (_: Exception) {
            null
        } finally {
            if (regionCrop != null && regionCrop !== source && regionCrop !== outBitmap) recycleQuietly(regionCrop)
            recycleQuietly(outBitmap)
        }
    }

    private fun decodeReferenceBitmapSafely(dataUriOrBase64: String): Bitmap? {
        if (dataUriOrBase64.length > MAX_BASE64_CHARS) return null
        val cleanB64 = dataUriOrBase64.substringAfter("base64,", dataUriOrBase64).trim()
        val bytes = try { Base64.decode(cleanB64, Base64.DEFAULT) } catch (_: Exception) { null } ?: return null
        if (bytes.isEmpty() || bytes.size > 5_000_000) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > MAX_DOC_IMAGE_DIM || bounds.outHeight / sample > MAX_DOC_IMAGE_DIM) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val orientation = try { ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED) } catch (_: Exception) { ExifInterface.ORIENTATION_UNDEFINED }
        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
            }
        }
        return if (!matrix.isIdentity) {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also { recycleQuietly(decoded) }
        } else decoded
    }

    private fun computeCosineSimilarity(vecA: FloatArray, vecB: FloatArray): Float {
        var dot = 0.0; var nA = 0.0; var nB = 0.0
        for (i in vecA.indices) {
            val a = vecA[i].toDouble(); val b = vecB[i].toDouble()
            dot += a * b; nA += a * a; nB += b * b
        }
        val denom = sqrt(nA) * sqrt(nB)
        return if (denom <= 1e-9 || !denom.isFinite()) Float.NaN else (dot / denom).toFloat()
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
            }
            webView.evaluateJavascript("if(window.handleHdFaceDetected) { window.handleHdFaceDetected(false, '', $failureData); }", null)
            val safeCb = if (callback == "onFaceLivenessResult" || callback == "handleHdFaceDetected") null else callback
            bridge.sendResponseToWeb(BridgeResponse(Actions.START_KYC, Status.ERROR, data = failureData, message = message), safeCb)
        }
    }

    fun stopScanner(isCancelled: Boolean = false, emitCancelCallback: Boolean = isCancelled) {
        isScanningActive = false
        isCapturing.set(false)
        clearCameraSessionTimeout()

        val hudToStop = hudView
        val overlayToRemove = overlayLayout
        hudView = null; overlayLayout = null; previewView = null

        cameraProvider?.let { unbindOwnUseCases(it) }

        val cleanup: () -> Unit = {
            hudToStop?.stopAnimation()
            overlayToRemove?.let { try { rootContainer.removeView(it) } catch (_: Exception) {} }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup() else mainHandler.post(cleanup)

        val cb = activeCallback
        activeCallback = null
        if (emitCancelCallback && cb != null && finalCallbackSent.compareAndSet(false, true)) {
            processingCancelled.set(true)
            clearAllTimeouts()
            bridge.sendResponseToWeb(BridgeResponse(Actions.START_KYC, Status.CANCELLED, message = "Face camera cancelled"), cb)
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
            if (!cameraExecutor.awaitTermination(DETECTOR_SHUTDOWN_DRAIN_MS, TimeUnit.MILLISECONDS)) cameraExecutor.shutdownNow()
        } catch (_: Exception) {
            try { cameraExecutor.shutdownNow() } catch (_: Exception) {}
        }

        val idleFutures = detectorLock.withLock { retireAllDetectorStatesLocked() }
        idleFutures.forEach { try { it.get(DETECTOR_SHUTDOWN_DRAIN_MS, TimeUnit.MILLISECONDS) } catch (_: Exception) {} }
    }

    private fun recycleQuietly(bitmap: Bitmap?) {
        try { if (bitmap != null && !bitmap.isRecycled) bitmap.recycle() } catch (_: Exception) {}
    }

    private fun safeDeleteFile(file: File?) {
        try { if (file != null && file.exists()) file.delete() } catch (_: Exception) {}
    }

    private inner class Face2dLandmarkHudView(context: Context) : View(context) {
        private val clearPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR); isAntiAlias = true }
        private val shadePaint = Paint().apply { color = Color.parseColor("#C8040D0A"); style = Paint.Style.FILL }
        private val ringBgPaint = Paint().apply { color = Color.parseColor("#4438BDF8"); style = Paint.Style.STROKE; strokeWidth = 6f; isAntiAlias = true }
        private val ringProgressPaint = Paint().apply { color = Color.parseColor("#00E676"); style = Paint.Style.STROKE; strokeWidth = 10f; strokeCap = Paint.Cap.ROUND; isAntiAlias = true }
        private val faceBoxPaint = Paint().apply { color = Color.parseColor("#8800E676"); style = Paint.Style.STROKE; strokeWidth = 2.5f; isAntiAlias = true }
        private val landmarkDotPaint = Paint().apply { color = Color.parseColor("#FF00E5FF"); style = Paint.Style.FILL; isAntiAlias = true }
        private val scanBeamPaint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 5f; isAntiAlias = true }
        private val guidePaint = Paint().apply { color = Color.WHITE; textSize = 36f; textAlign = Paint.Align.CENTER; isAntiAlias = true; setShadowLayer(8f, 0f, 0f, Color.BLACK) }
        private val stepTextPaint = Paint().apply { color = Color.WHITE; textSize = 27f; isAntiAlias = true; setShadowLayer(6f, 0f, 0f, Color.BLACK) }
        private val stepDonePaint = Paint().apply { color = Color.parseColor("#00E676"); textSize = 27f; isAntiAlias = true }
        private val panelBgPaint = Paint().apply { color = Color.parseColor("#CC071E17"); style = Paint.Style.FILL }
        private val head3dPaint = Paint().apply { color = Color.parseColor("#38BDF8"); style = Paint.Style.STROKE; strokeWidth = 4f; isAntiAlias = true }
        private val arrowPaint = Paint().apply { color = Color.parseColor("#FACC15"); style = Paint.Style.STROKE; strokeWidth = 6f; strokeCap = Paint.Cap.ROUND; isAntiAlias = true }

        private val ovalBounds = RectF()
        private var guideText = "ফ্রেমের ভেতরে মুখ আনুন"
        private var progress = 0f
        private var scanPhase = 0f
        private var animPhase = 0f
        private var animator: ValueAnimator? = null
        private var mappedFaceRect: RectF? = null
        private var mappedLandmarks: List<PointF> = emptyList()
        private var lastTickedStep: ChallengeStep? = null
        private var tickFlashUntilMs = 0L

        private var challengeUiState = ChallengeUiState(
            steps = ChallengeStep.entries,
            completedSteps = emptySet(),
            currentStep = ChallengeStep.TURN_LEFT,
            currentProgress = 0f,
            guideText = ChallengeStep.TURN_LEFT.hintBn,
            accentColor = Color.parseColor("#38BDF8")
        )

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            val ovalW = w * 0.72f
            val ovalH = ovalW * 1.28f
            val left = (w - ovalW) / 2f
            val top = h * 0.14f
            ovalBounds.set(left, top, left + ovalW, top + ovalH)

            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1600
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    val v = it.animatedValue as Float
                    scanPhase = v
                    animPhase = (v * 2f - 1f)
                    invalidate()
                }
                start()
            }
        }

        fun setChallengeState(state: ChallengeUiState) {
            challengeUiState = state
            guideText = state.guideText
            progress = state.currentProgress
            ringProgressPaint.color = state.accentColor
            postInvalidate()
        }

        fun triggerStepTick(step: ChallengeStep) {
            lastTickedStep = step
            tickFlashUntilMs = SystemClock.elapsedRealtime() + 900L
            postInvalidate()
        }

        fun updateOverlay(
            face: Face?,
            imgW: Int,
            imgH: Int,
            guide: String,
            accentColor: Int,
            progress: Float,
            challengeState: ChallengeUiState? = null
        ) {
            guideText = guide
            this.progress = progress
            ringProgressPaint.color = accentColor
            challengeState?.let { challengeUiState = it }

            if (face == null || imgW <= 0 || imgH <= 0 || width <= 0 || height <= 0) {
                mappedFaceRect = null
                mappedLandmarks = emptyList()
            } else {
                val scale = max(width.toFloat() / imgW.toFloat(), height.toFloat() / imgH.toFloat())
                val offsetX = (width - imgW * scale) / 2f
                val offsetY = (height - imgH * scale) / 2f
                fun mapPt(pt: PointF) = PointF(width - (pt.x * scale + offsetX), pt.y * scale + offsetY)
                val b = face.boundingBox
                val p1 = mapPt(PointF(b.left.toFloat(), b.top.toFloat()))
                val p2 = mapPt(PointF(b.right.toFloat(), b.bottom.toFloat()))
                mappedFaceRect = RectF(min(p1.x, p2.x), min(p1.y, p2.y), max(p1.x, p2.x), max(p1.y, p2.y))
                mappedLandmarks = face.allLandmarks.map { mapPt(it.position) }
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
            if (progress > 0f) canvas.drawArc(ovalBounds, -90f, progress * 360f, false, ringProgressPaint)

            mappedFaceRect?.let { canvas.drawRect(it, faceBoxPaint) }
            mappedLandmarks.forEach { canvas.drawCircle(it.x, it.y, 5.5f, landmarkDotPaint) }

            val beamY = ovalBounds.top + ovalBounds.height() * scanPhase
            scanBeamPaint.shader = LinearGradient(
                ovalBounds.left, beamY, ovalBounds.right, beamY,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#00E5FF"), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawLine(ovalBounds.left + 20f, beamY, ovalBounds.right - 20f, beamY, scanBeamPaint)

            // Bottom 3D Guide + Checklist Panel
            val panelTop = max(ovalBounds.bottom + 24f, h * 0.62f)
            val panelRect = RectF(24f, panelTop, w - 24f, h - 28f)
            canvas.drawRoundRect(panelRect, 28f, 28f, panelBgPaint)

            // 3D-style animated head icon on left
            val cx = panelRect.left + 92f
            val cy = panelRect.top + 108f
            val headRx = 42f
            val headRy = 52f
            val shiftX = when (challengeUiState.currentStep) {
                ChallengeStep.TURN_LEFT -> -abs(animPhase) * 18f
                ChallengeStep.TURN_RIGHT -> abs(animPhase) * 18f
                else -> 0f
            }
            val shiftY = when (challengeUiState.currentStep) {
                ChallengeStep.NOD_UP_DOWN -> animPhase * 14f
                else -> 0f
            }
            val headRect = RectF(cx - headRx + shiftX, cy - headRy + shiftY, cx + headRx + shiftX, cy + headRy + shiftY)
            canvas.drawOval(headRect, head3dPaint)
            // Eyes & mouth in 3D head
            val eyeClosed = challengeUiState.currentStep == ChallengeStep.BLINK_EYES && abs(animPhase) > 0.6f
            if (eyeClosed) {
                canvas.drawLine(cx - 20f + shiftX, cy - 8f + shiftY, cx - 8f + shiftX, cy - 8f + shiftY, head3dPaint)
                canvas.drawLine(cx + 8f + shiftX, cy - 8f + shiftY, cx + 20f + shiftX, cy - 8f + shiftY, head3dPaint)
            } else {
                canvas.drawCircle(cx - 14f + shiftX, cy - 8f + shiftY, 4.5f, landmarkDotPaint)
                canvas.drawCircle(cx + 14f + shiftX, cy - 8f + shiftY, 4.5f, landmarkDotPaint)
            }
            val mouthOpen = challengeUiState.currentStep == ChallengeStep.OPEN_CLOSE_MOUTH && abs(animPhase) > 0.45f
            if (mouthOpen) {
                canvas.drawOval(RectF(cx - 12f + shiftX, cy + 12f + shiftY, cx + 12f + shiftX, cy + 28f + shiftY), arrowPaint)
            } else {
                canvas.drawLine(cx - 12f + shiftX, cy + 18f + shiftY, cx + 12f + shiftX, cy + 18f + shiftY, head3dPaint)
            }
            // Directional arrow
            when (challengeUiState.currentStep) {
                ChallengeStep.TURN_LEFT -> drawArrow(canvas, cx + 20f, cy + 72f, cx - 44f, cy + 72f)
                ChallengeStep.TURN_RIGHT -> drawArrow(canvas, cx - 20f, cy + 72f, cx + 44f, cy + 72f)
                ChallengeStep.NOD_UP_DOWN -> {
                    drawArrow(canvas, cx, cy + 62f, cx, cy + 44f)
                    drawArrow(canvas, cx, cy + 76f, cx, cy + 94f)
                }
                else -> Unit
            }

            // Checklist with tick marks on right
            var yCursor = panelRect.top + 48f
            val textStartX = panelRect.left + 168f
            for (step in challengeUiState.steps) {
                val done = challengeUiState.completedSteps.contains(step)
                val active = step == challengeUiState.currentStep
                val mark = when {
                    done -> "✓"
                    active -> "▸"
                    else -> "•"
                }
                val paint = when {
                    done -> stepDonePaint
                    active -> guidePaint.apply { textSize = 28f; textAlign = Paint.Align.LEFT }
                    else -> stepTextPaint
                }
                canvas.drawText("$mark ${step.titleBn}", textStartX, yCursor, paint)
                yCursor += 38f
            }

            // Instruction banner
            guidePaint.textSize = 31f
            guidePaint.textAlign = Paint.Align.CENTER
            val tickNotice = if (lastTickedStep != null && SystemClock.elapsedRealtime() < tickFlashUntilMs) {
                "✓ ${lastTickedStep!!.titleBn} সম্পন্ন!  "
            } else ""
            canvas.drawText("$tickNotice$guideText", w / 2f, panelRect.bottom - 18f, guidePaint)
        }

        private fun drawArrow(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
            canvas.drawLine(x1, y1, x2, y2, arrowPaint)
            val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
            val headLen = 16.0
            val p1x = x2 - headLen * cos(angle - 0.5)
            val p1y = y2 - headLen * sin(angle - 0.5)
            val p2x = x2 - headLen * cos(angle + 0.5)
            val p2y = y2 - headLen * sin(angle + 0.5)
            val path = Path().apply {
                moveTo(x2, y2)
                lineTo(p1x.toFloat(), p1y.toFloat())
                moveTo(x2, y2)
                lineTo(p2x.toFloat(), p2y.toFloat())
            }
            canvas.drawPath(path, arrowPaint)
        }
    }
}
