package com.lumapro.camera.camera

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraExtensionSession
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.provider.MediaStore
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import androidx.annotation.RequiresApi
import com.lumapro.camera.gl.CinemaGlEngine
import com.lumapro.camera.model.AntibandingMode
import com.lumapro.camera.model.AspectRatioMode
import com.lumapro.camera.model.CameraMode
import com.lumapro.camera.model.CaptureStage
import com.lumapro.camera.model.ColorPreset
import com.lumapro.camera.model.FilterCategory
import com.lumapro.camera.model.FormatUtils
import com.lumapro.camera.model.HdrMode
import com.lumapro.camera.model.LensInfo
import com.lumapro.camera.model.ManualCameraControls
import com.lumapro.camera.model.NightModeSetting
import com.lumapro.camera.model.PhotoCaptureFormat
import com.lumapro.camera.model.PortraitEngineMode
import com.lumapro.camera.model.ShotQueueStatus
import com.lumapro.camera.model.VideoBitrate
import com.lumapro.camera.model.VideoEncoderType
import com.lumapro.camera.model.VideoFps
import com.lumapro.camera.model.VideoPipelineMode
import com.lumapro.camera.model.VideoQualityPreset
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * LumaPro v15.0 Phase 5C Camera2 Controller — Zero-Copy NDK AHB Ring -> Dual-Queue Vulkan 1.3 Compute
 * + 100% Built-in rodin Native HAL Features (Zero bundled ML models):
 * - Camera2 BOKEH (id=2) & HDR (id=3) Extensions, ID=4 VSDOF Stereo + 4K Video Bokeh, Xiaomi MiBokeh/Relight
 * - Native Xiaomi/MTK ASD Scene Advisor + Lens Smudge (ADD) warning
 * - Native APU Object & Eye Focus Tracking (/vendor/etc/camera/af_track_*.dla)
 * - Native Xiaomi Beauty + lightweight pure-GLSL/Vulkan bilateral fallback when ignored
 * - Native ISP SR/AIUR, Video AINR, UltraWide LDC, and honest live runtime verification!
 */
class LumaCameraController(
    private val context: Context,
    private val glEngine: CinemaGlEngine,
    private val onStatus: (message: String, isDebugOrInfo: Boolean) -> Unit,
    private val onTelemetry: (iso: Int, expNs: Long) -> Unit,
    private val onStreamResolutionChanged: (String) -> Unit,
    private val onMediaSaved: (Uri, Bitmap?) -> Unit,
    private val onRecordingChanged: (Boolean) -> Unit,
    private val onBusyChanged: (Boolean) -> Unit = {},
    private val onQueueChanged: (ShotQueueStatus) -> Unit = {},
    private val onHardwareHistogram: (bins: FloatArray, clippedPct: Float, source: String) -> Unit = { _, _, _ -> },
    private val onInstantPostview: (Bitmap) -> Unit = {},
    private val onThermalOrFaceUpdate: (thermalStatus: Int, faceCount: Int) -> Unit = { _, _ -> },
    private val onCaptureStageChanged: (stage: CaptureStage, collected: Int, target: Int) -> Unit = { _, _, _ -> },
    private val onBurstCollectedHaptic: () -> Unit = {},
    private val onSceneSignalsUpdate: (
        signals: AiSceneAdvisor.HalSceneSignals,
        autoNightRec: Boolean,
        zslBuffered: Int,
        liveProbeSummary: String,
    ) -> Unit = { _, _, _, _ -> },
    private val onTrackingOverlayUpdate: (LiveTrackingOverlay) -> Unit = {},
    private val onNativeFeaturesUpdated: (List<RodinFeatureStatus>) -> Unit = {},
    private val onSkinSmoothFallbackChanged: (Float) -> Unit = {},
) {
    companion object {
        private const val MAX_IN_FLIGHT_BURSTS = 2
        // Histogram & Video
        private const val K_HIST_ENABLE = "xiaomi.pro.video.histogram.stats.enabled"
        private const val K_HIST_RGB = "xiaomi.histogram.stats.rgb"
        private const val K_VIDEO_LOG = "xiaomi.pro.video.log.enabled"
        private const val K_MTK_HFPS = "com.mediatek.streamingfeature.hfpsMode"
        private const val K_MTK_VIDEO_AINR = "com.mediatek.videoainrfeature.videoAinrModes"
        private const val K_UW_LDC = "xiaomi.distortion.ultraWideDistortionLevel"
        private const val K_DEPURPLE = "xiaomi.depurple.enabled"
        // Native ASD + MISD + Lens Smudge ADD
        private const val K_ASD_ENABLE = "xiaomi.ai.asd.enabled"
        private const val K_ASD_PERIOD = "xiaomi.ai.asd.period"
        private const val K_ASD_SCENE = "xiaomi.ai.asd.sceneDetected"
        private const val K_ASD_APPLIED = "xiaomi.ai.asd.sceneApplied"
        private const val K_ASD_AVAIL = "xiaomi.ai.asd.availableSceneMode"
        private const val K_ASD_MOON = "xiaomi.ai.asd.algoSceneDetectedMoon"
        private const val K_ASD_DOC = "xiaomi.ai.asd.algoSceneDetectedDocument"
        private const val K_ASD_FIREWORKS = "xiaomi.ai.asd.algoSceneDetectedFireworks"
        private const val K_ASD_INDOOR = "xiaomi.ai.asd.algoSceneDetectedIndoor"
        private const val K_MISD_NONSEM = "xiaomi.ai.misd.NonSemanticScene"
        private const val K_MISD_STATE = "xiaomi.ai.misd.StateScene"
        private const val K_MISD_SNIGHT = "xiaomi.ai.misd.superNightCaptureMode"
        private const val K_MISD_UW_REC = "xiaomi.ai.misd.ultraWideRecommended"
        private const val K_LENS_DIRTY_ENABLE = "xiaomi.ai.add.enabled"
        private const val K_LENS_DIRTY = "xiaomi.ai.add.lensDirtyDetected"
        private const val K_MTK_ASD_MODE = "com.mediatek.facefeature.asdmode"
        private const val K_MTK_ASD_RES = "com.mediatek.facefeature.asdresult"
        // AWB CCT
        private const val K_MTK_CCT = "com.mediatek.3afeature.awbCct"
        private const val K_MI_CCT = "xiaomi.camera.awb.cct"
        // Portrait / VSDOF / MiBokeh / Relight / Video Bokeh
        private const val K_MULTICAM_MODE = "com.mediatek.multicamfeature.multiCamFeatureMode"
        private const val K_VSDOF_PREVIEW_MODE = "com.mediatek.vsdoffeature.vsdofFeaturePreviewMode"
        private const val K_VSDOF_PREVIEW_SIZE = "com.mediatek.vsdoffeature.vsdofFeaturePreviewSize"
        private const val K_VSDOF_DOF_LEVEL = "com.mediatek.stereofeature.doflevel"
        private const val K_VSDOF_RES_DOF = "com.mediatek.stereofeature.resultdoflevel"
        private const val K_VSDOF_STEREO_WARN = "com.mediatek.stereofeature.stereowarning"
        private const val K_VSDOF_WARN = "com.mediatek.vsdoffeature.vsdofFeatureWarning"
        private const val K_VSDOF_SHAPE = "com.mediatek.vsdoffeature.vsdofFeatureBokehShape"
        private const val K_VSDOF_BRIGHT = "com.mediatek.vsdoffeature.vsdofFeatureBokehBrightness"
        private const val K_SESS_BOKEH_MODE = "com.xiaomi.sessionparams.BokehMode"
        private const val K_SESS_BOKEH_MD = "com.xiaomi.sessionparams.bokehMDmode"
        private const val K_SESS_BOKEH_ROLE = "com.xiaomi.sessionparams.bokehRole"
        private const val K_MIBOKEH_ENABLE = "com.xiaomi.algo.mibokehEnable"
        private const val K_MIBOKEH_FNUM = "com.xiaomi.algo.bokeh.fNumberApplied"
        private const val K_BOKEH_MD_MODE = "xiaomi.bokeh.MDMode"
        private const val K_PORTRAIT_LIGHT = "xiaomi.portrait.lighting"
        private const val K_AI_SEGMENT = "xiaomi.ai.segment.enabled"
        private const val K_VBOKEH_REAR = "com.xiaomi.algo.videoBokehRearEnabled"
        private const val K_VBOKEH_FRONT = "com.xiaomi.algo.videoBokehFrontEnabled"
        private const val K_VBOKEH_PARAM_BACK = "xiaomi.videoBokehParam.back"
        private const val K_VBOKEH_PARAM_FRONT = "xiaomi.videoBokehParam.front"
        // APU Object & Eye Focus Tracking
        private const val K_TRACK_MODE = "com.mediatek.trackingaffeature.trackingafMode"
        private const val K_TRACK_REGION = "com.mediatek.trackingaffeature.trackingafRegion"
        private const val K_TRACK_CANCEL = "com.mediatek.trackingaffeature.trackingafCancel"
        private const val K_TRACK_TARGET = "com.mediatek.trackingaffeature.trackingafTarget"
        private const val K_TRACK_NOOBJ = "com.mediatek.trackingaffeature.trackingafNoObject"
        private const val K_OBJ_FEAT_EN = "com.xiaomi.objectTrackingConfig.FeatureEnable"
        private const val K_OBJ_EN = "com.xiaomi.objectTrackingConfig.Enable"
        private const val K_OBJ_REG_ROI = "com.xiaomi.objectTrackingConfig.RegisterROI"
        private const val K_OBJ_CANCEL = "com.xiaomi.objectTrackingConfig.CancelTouchTrackAF"
        private const val K_OBJ_EYE_EN = "com.xiaomi.objectTrackingConfig.eyeEnable"
        private const val K_OBJ_RES_ROI = "com.xiaomi.objectTrackingResults.ResultROI"
        private const val K_OBJ_EYE_POS = "com.xiaomi.objectEyeResults.EyePosition"
        private const val K_CINE_FOCUS_RES = "com.xiaomi.cinematicIntellFocus.Results"
        private const val K_CINE_FOCUS_UNLOCK = "com.xiaomi.cinematicIntellFocus.UnlockTouchAF"
        // Native Beauty
        private const val K_BEAUTY_SMOOTH = "xiaomi.beauty.skinSmoothRatio"
        private const val K_ALGO_BEAUTY_SMOOTH = "com.xiaomi.algo.beautySkinSmoothRatio"
        private const val K_BEAUTY_MODE = "xiaomi.beauty.beautyMode"
        private const val K_BEAUTY_LEVEL = "xiaomi.beauty.beautyLevelApplied"
        private const val K_BEAUTY_SPOTLESS = "xiaomi.beauty.Spotless"
        private const val K_PORTRAIT_REPAIR = "xiaomi.protraitrepair.enabled"
        // Native ISP Super-Res / AIUR / SDK Unlock
        private const val K_ISP_SR_EN = "xiaomi.superResolution.enabled"
        private const val K_HDR_SR_EN = "xiaomi.hdr.sr.enabled"
        private const val K_QUAD_SR_EN = "xiaomi.quad.raw.sr.enabled"
        private const val K_AIUR_EN = "xiaomi.aiur.enabled"
        private const val K_SDK_ENABLED = "com.xiaomi.camera.sdk.enabled"
        private const val K_MIVI2_3RD = "com.xiaomi.mivi2.miui3rd"
        private const val K_SESS_3RD_YUV = "com.xiaomi.sessionparams.thirdPartyYUVSnapshot"
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    private val openLock = Any()
    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val computeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "LumaVulkanCompute").apply {
            isDaemon = true
        }
    }
    private val stillPipeline = VulkanComputeStillPipeline()
    private val motionPhotoRecorder = MotionPhotoRecorder()

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var extensionSession: CameraExtensionSession? = null
    private var activeExtensionMode: Int = -1
    private var activeOpenedCameraId: String? = null
    private var vsdofStereoCameraId: String? = null
    private var characteristics: CameraCharacteristics? = null
    private var glInputSurfaceTexture: SurfaceTexture? = null
    private var glInputSurface: Surface? = null

    private var jpegReader: ImageReader? = null
    private var nativeRawRingHandle: Long = 0L
    private var nativeRawSurface: Surface? = null
    @Volatile
    private var activeNativeRingSummary: String = ""
    private var rawVideoReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null
    private var recordingPfd: ParcelFileDescriptor? = null
    private var pendingRecordingUri: Uri? = null
    private var activeRecordingIsDirect = false
    private var activeSessionUsesLiveRaw = false

    private var currentLens: LensInfo? = null
    private var currentMode: CameraMode = CameraMode.PHOTO
    private var currentPhotoFormat: PhotoCaptureFormat = PhotoCaptureFormat.XYDRI_SUPER_RES
    private var currentVideoPipeline: VideoPipelineMode = VideoPipelineMode.GPU_LUT_LOG
    private var currentControls: ManualCameraControls = ManualCameraControls()
    private var currentVideoQuality: VideoQualityPreset = VideoQualityPreset.UHD_4K
    private var currentAspectRatio: AspectRatioMode = AspectRatioMode.RATIO_4_3
    private var currentVideoFps: VideoFps = VideoFps.FPS_60
    private var currentVideoBitrate: VideoBitrate = VideoBitrate.M150
    private var currentEncoder: VideoEncoderType = VideoEncoderType.HEVC_H265

    // Persistent AF/AE regions + face-aware AE fallback + lock state
    @Volatile
    private var activeAfRegion: MeteringRectangle? = null
    @Volatile
    private var activeAeRegion: MeteringRectangle? = null
    @Volatile
    private var faceAutoAeRegion: MeteringRectangle? = null
    private var lastFaceAeUpdateMs: Long = 0L
    private var lastFaceSeenMs: Long = 0L
    private var lastMeteringPulseMs: Long = 0L
    @Volatile
    private var lastDetectedFaceCount: Int = 0
    @Volatile
    private var aeAfLocked: Boolean = false

    // Sensor-anchored Manual WB snapshot (eliminates green viewfinder on AWB-Off!)
    @Volatile
    private var lastAutoAwbGains: RggbChannelVector? = null
    @Volatile
    private var lastAutoCcmTransform: ColorSpaceTransform? = null
    @Volatile
    private var lastAutoCctKelvin: Int = 5500
    @Volatile
    private var wbManualAnchorGains: RggbChannelVector? = null
    @Volatile
    private var wbManualAnchorKelvin: Int = 5500
    @Volatile
    private var wbManualAnchorCcm: ColorSpaceTransform? = null

    // Gyro tripod stability + auto-night detection + quick-burst state
    @Volatile
    private var isTripodStable: Boolean = false
    @Volatile
    private var autoNightRecommended: Boolean = false
    private val quickBurstActive = AtomicBoolean(false)
    private var quickBurstRunnable: Runnable? = null

    // Dynamic per-camera vendor key lookup maps (100% crash-proof, zero hardcoded type assumptions!)
    private var reqKeyMap: Map<String, CaptureRequest.Key<*>> = emptyMap()
    private var resKeyMap: Map<String, CaptureResult.Key<*>> = emptyMap()
    private var sessKeyMap: Map<String, CaptureRequest.Key<*>> = emptyMap()
    private var staticAiEnhancementVer: String? = null
    private var staticBokehRelightModes: String? = null
    private var staticMfnrBokehSupported: String? = null
    @Volatile
    private var vendorBeautyEchoedActive: Boolean = false
    @Volatile
    private var lastReportedSkinFallback: Float = -1f
    @Volatile
    private var activeTrackingRoiRect: Rect? = null
    @Volatile
    private var liveProbeCapturedOnce: Boolean = false
    private var lastLiveProbeMs: Long = 0L
    private var lastThermalPollMs: Long = 0L
    private var lastHardwareHistMs: Long = 0L
    private var lastSceneEvalMs: Long = 0L

    // Live RAW Video pipelined frame gating + generation guard (prevents Cinema -> Video use-after-close crash!)
    private val rawVideoFramesInFlight = AtomicInteger(0)
    private val rawVideoSessionGen = AtomicInteger(0)
    private var liveRawFrameCounter = 0
    private var smoothedLiveRawGain = 1.6f

    // Serialized Camera2 open/close state machine (eliminates MediaTek Code 4 ERROR_CAMERA_DEVICE on lens switch!)
    private val cameraOpenGeneration = AtomicInteger(0)
    private var cameraClosing: Boolean = false
    private var pendingOpenForceBaseLens: Boolean? = null
    private var cameraCloseWatchdog: Runnable? = null
    private var cameraOpenRetryCount: Int = 0
    private var vsdofFrameWatchdog: Runnable? = null
    @Volatile
    private var vsdofReceivedAnyFrame: Boolean = false

    // Multi-frame JPEG MFNR fallback (ONLY for non-RAW lenses)
    private val mfnrLock = Any()
    private var mfnrTargetCount = 0
    private val mfnrFrames = ArrayList<Bitmap>(4)

    // Phase 5B: 2-in-flight Detached NDK Zero-Copy AHB RAW16 Ring -> Vulkan 1.3 Queue #1 Compute
    private val rawBurstLock = Any()
    private var rawBurstActive = false
    private var nativeBurstRingHandle = 0L
    private var nativeBurstBlk4 = floatArrayOf(64f, 64f, 64f, 64f)
    private var nativeBurstAwb = floatArrayOf(1f, 1f, 1f)
    private var nativeBurstCcm = FloatArray(9)
    private var nativeBurstLsc = RawBurstMerger.LensShadingData.IDENTITY
    private var rawBurstSize = Size(4096, 3072)
    private var rawBurstTargetCount = 0
    private var rawBurstRequestedCount = 0
    private var rawBurstIsNight = false
    private var rawBurstIsLongExposure = false
    private var rawBurstIsPureZero = false
    private var rawBurstUpscale = 1.0f
    private var rawBurstZoomRatio = 1.0f
    private var rawBurstSaveDng = false
    private var rawBurstMergedDng = true
    private var rawBurstUltraHdr = true
    private var rawBurstApplyFrame = false
    private var rawBurstFrameSignature = "POCO X7 Pro · LumaPro"
    private var rawBurstMotionPhoto = false
    private var rawBurstShutterMonoNs = 0L
    private var rawBurstFaceSkinGuard = false
    private var rawBurstHdrLtmStrength = 0.72f
    private var rawBurstEvBiasMul = 1.0f
    private var rawBurstDefringeStrength = 0.55f
    private var rawBurstTag = "XydriRAW"
    private val pendingDngResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    @Volatile
    private var pendingBurstRefResult: TotalCaptureResult? = null
    private var rawBurstTimeoutRunnable: Runnable? = null

    private val inFlightCapturing = AtomicInteger(0)
    private val inFlightDeveloping = AtomicInteger(0)
    @Volatile
    private var lastThermalThrottleNote: String? = null
    @Volatile
    private var fgsActive: Boolean = false

    fun activeNativeRingSummary(): String = activeNativeRingSummary

    fun setTripodStable(stable: Boolean) {
        isTripodStable = stable
    }

    fun startQuickBurst() {
        if (currentMode.isVideo) return
        if (quickBurstActive.getAndSet(true)) return
        val loop = object : Runnable {
            override fun run() {
                if (!quickBurstActive.get() || currentMode.isVideo) return
                if (inFlightCapturing.get() == 0 && inFlightDeveloping.get() < MAX_IN_FLIGHT_BURSTS) {
                    capturePhoto()
                }
                if (quickBurstActive.get()) {
                    camHandler?.postDelayed(this, 360L)
                }
            }
        }
        quickBurstRunnable = loop
        camHandler?.post(loop)
    }

    fun stopQuickBurst() {
        quickBurstActive.set(false)
        quickBurstRunnable?.let { camHandler?.removeCallbacks(it) }
        quickBurstRunnable = null
    }

    private fun computeMotionPhotoSize(): Pair<Int, Int> = when (currentAspectRatio) {
        AspectRatioMode.RATIO_4_3 -> 1080 to 1440     // Exact 3:4 upright portrait match to 3072x4096 / 6144x8192!
        AspectRatioMode.RATIO_9_16 -> 1080 to 1920
        AspectRatioMode.RATIO_16_9 -> 1440 to 816
        AspectRatioMode.RATIO_239_1 -> 1440 to 608
        AspectRatioMode.RATIO_1_1 -> 1080 to 1080
    }

    private fun syncMotionPhotoRecorder() {
        val want = currentControls.motionPhotoEnabled && !currentMode.isVideo && !isRecording
        if (want) {
            val (mw, mh) = computeMotionPhotoSize()
            if (!motionPhotoRecorder.isRunningWithSize(mw, mh)) {
                motionPhotoRecorder.start(glEngine, mw, mh)
            }
        } else if (motionPhotoRecorder.isRunning()) {
            motionPhotoRecorder.stop(glEngine)
        }
    }

    @Volatile
    private var isRecording = false

    @Volatile
    private var latestRepeatingResult: TotalCaptureResult? = null
    private var lastTelemetryMs = 0L

    private fun emitStatus(msg: String, isDebugOrInfo: Boolean = false) {
        onStatus(msg, isDebugOrInfo)
    }

    private fun notifyQueueStatus() {
        val cap = inFlightCapturing.get().coerceAtLeast(0)
        val dev = inFlightDeveloping.get().coerceAtLeast(0)
        val status = ShotQueueStatus(
            capturingCount = cap,
            developingCount = dev,
            thermalThrottleNote = lastThermalThrottleNote,
        )
        onQueueChanged(status)
        onBusyChanged(status.isBusy)

        if (cap == 0 && dev == 0) {
            onCaptureStageChanged(CaptureStage.IDLE, 0, 0)
        }

        if (dev >= 2) {
            fgsActive = true
            ShotQueueService.update(context, dev)
        } else if (dev == 0 && fgsActive) {
            fgsActive = false
            ShotQueueService.update(context, 0)
        } else if (fgsActive) {
            ShotQueueService.update(context, dev)
        }
    }

    private fun readThermalStatus(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return try {
            powerManager?.currentThermalStatus ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun computeEffectiveBurstFrames(requested: Int): Pair<Int, String?> {
        var cap = requested.coerceIn(
            ManualCameraControls.MIN_RAW_BURST_FRAMES,
            ManualCameraControls.MAX_RAW_BURST_FRAMES
        )
        var note: String? = null
        val thermal = readThermalStatus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Honor user's 2F..32F selection at NORMAL & MODERATE; only step down at SEVERE/CRITICAL!
            when {
                thermal >= PowerManager.THERMAL_STATUS_CRITICAL -> {
                    if (cap > 8) {
                        cap = 8
                        note = "حرارة حرجة (8F)"
                    }
                }
                thermal >= PowerManager.THERMAL_STATUS_SEVERE -> {
                    if (cap > 16) {
                        cap = 16
                        note = "تنظيم حراري (16F)"
                    }
                }
            }
        }
        try {
            val memInfo = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(memInfo)
            if (memInfo.lowMemory || memInfo.availMem < 550L * 1024L * 1024L) {
                if (cap > 12) {
                    cap = 12
                    if (note == null) note = "حماية الذاكرة (12F)"
                }
            }
        } catch (_: Throwable) {}

        // While Shot #1 holds slots in the 34-slot ring during Vulkan Queue #1 develop, keep Shot #2 <= 12F so zero overflow!
        if (inFlightDeveloping.get() > 0 && cap > 12) {
            cap = 12
            if (note == null) note = "طابور متوازي (12F)"
        }
        lastThermalThrottleNote = note
        return cap to note
    }

    fun startThread() {
        synchronized(openLock) {
            if (camThread != null) return
            camThread = HandlerThread("LumaCamera2Thread", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
            camHandler = Handler(camThread!!.looper)
        }
    }

    fun attachGlSurfaceTexture(st: SurfaceTexture) {
        val shouldOpen: Boolean
        synchronized(openLock) {
            glInputSurfaceTexture = st
            glInputSurface?.release()
            glInputSurface = Surface(st)
            shouldOpen = currentLens != null
        }
        if (shouldOpen) {
            startThread()
            camHandler?.post { openCurrentCamera() }
        }
    }

    fun configureAndOpen(
        lens: LensInfo,
        mode: CameraMode,
        photoFormat: PhotoCaptureFormat,
        videoPipeline: VideoPipelineMode,
        controls: ManualCameraControls,
        videoQuality: VideoQualityPreset,
        aspectRatio: AspectRatioMode,
        videoFps: VideoFps,
        videoBitrate: VideoBitrate,
        encoder: VideoEncoderType,
    ) {
        if (isRecording && activeRecordingIsDirect) {
            emitStatus("لتبديل العدسات أثناء التصوير اختر وضع (RAW DirectLog) أو (GPU / LOG) قبل بدء التسجيل")
            return
        }

        val shouldOpen: Boolean
        synchronized(openLock) {
            currentLens = lens
            currentMode = mode
            currentPhotoFormat = photoFormat
            currentVideoPipeline = videoPipeline
            currentControls = controls
            currentVideoQuality = videoQuality
            currentAspectRatio = aspectRatio
            currentVideoFps = videoFps
            currentVideoBitrate = videoBitrate
            currentEncoder = encoder
            shouldOpen = glInputSurface != null
        }
        glEngine.setVideoMode(mode.isVideo)
        syncSkinSmoothFallback(controls)
        syncMotionPhotoRecorder()
        if (shouldOpen) {
            startThread()
            camHandler?.post { openCurrentCamera() }
        }
    }

    fun isDirectHardwareRecording(): Boolean = isRecording && activeRecordingIsDirect

    private fun resolveEffectiveCameraId(lens: LensInfo): String {
        val wantsVsdofCamera = !lens.isFront && (
            (currentMode == CameraMode.PORTRAIT && currentControls.portraitEngine == PortraitEngineMode.VSDOF_ID4_STEREO) ||
                (currentMode.isVideo && currentControls.videoBokehEnabled)
            )
        if (wantsVsdofCamera) {
            val cached = vsdofStereoCameraId ?: SensorInspector.findVsdofStereoCameraId(context).also {
                vsdofStereoCameraId = it
            }
            if (cached != null) return cached
        }
        return lens.cameraId
    }

    private fun syncSkinSmoothFallback(controls: ManualCameraControls) {
        // Strictly scope Beauty smoothing to Portrait mode so normal Photo / 50MP Sabre NEVER inherits Beauty by surprise!
        val level = if (currentMode == CameraMode.PORTRAIT) controls.skinSmoothLevel.coerceIn(0, 100) else 0
        val lens = currentLens
        val isCustomRawStill = lens != null && !currentMode.isVideo && wantsComputationalRawPhoto(lens)
        val fallback = if (level <= 0) {
            0f
        } else if (!vendorBeautyEchoedActive || isCustomRawStill) {
            (level / 100f).coerceIn(0f, 1f)
        } else {
            0f
        }
        if (abs(fallback - lastReportedSkinFallback) > 0.005f) {
            lastReportedSkinFallback = fallback
            onSkinSmoothFallbackChanged(fallback)
        }
    }

    fun updateControls(controls: ManualCameraControls) {
        val prev = currentControls
        // Snapshot live hardware AWB gains & CCM the instant user switches AWB Auto -> OFF (zero green cast, zero color jump!)
        if (prev.wbAuto && !controls.wbAuto) {
            val snapGains = lastAutoAwbGains ?: fallbackSensorAwbGains()
            val snapCcm = lastAutoCcmTransform ?: buildFallbackColorSpaceTransform()
            wbManualAnchorGains = snapGains
            wbManualAnchorCcm = snapCcm
            wbManualAnchorKelvin = controls.wbKelvin.coerceIn(2200, 9000)
        } else if (!prev.wbAuto && controls.wbAuto) {
            wbManualAnchorGains = null
            wbManualAnchorCcm = null
        }

        currentControls = controls
        if (!controls.showHistogram) {
            glEngine.setExternalHardwareHistogramActive(false)
        }
        if (!controls.objectTrackingEnabled && !controls.eyeTrackingEnabled) {
            activeTrackingRoiRect = null
            onTrackingOverlayUpdate(LiveTrackingOverlay())
        }
        if (prev.zslPreBufferEnabled != controls.zslPreBufferEnabled && nativeRawRingHandle != 0L) {
            val cfa = characteristics?.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
            NativeRawPipeline.setZslPreBuffer(nativeRawRingHandle, controls.zslPreBufferEnabled, cfa, 8)
        }
        if (prev.motionPhotoEnabled != controls.motionPhotoEnabled) {
            syncMotionPhotoRecorder()
        }
        if (prev.skinSmoothLevel != controls.skinSmoothLevel) {
            if (controls.skinSmoothLevel <= 0) {
                vendorBeautyEchoedActive = false
            }
            syncSkinSmoothFallback(controls)
        }

        val lens = currentLens
        val desiredCamId = lens?.let { resolveEffectiveCameraId(it) }
        val needsReopenCamera = !isRecording && desiredCamId != null && desiredCamId != activeOpenedCameraId
        val needsSessionRebuild = !isRecording && (
            (currentMode == CameraMode.PORTRAIT && prev.portraitEngine != controls.portraitEngine) ||
                prev.objectTrackingEnabled != controls.objectTrackingEnabled ||
                prev.videoAinrEnabled != controls.videoAinrEnabled ||
                prev.videoBokehEnabled != controls.videoBokehEnabled ||
                prev.nativeSdkUnlockFlags != controls.nativeSdkUnlockFlags
            )

        if (needsReopenCamera) {
            camHandler?.post { openCurrentCamera() }
            return
        }
        if (needsSessionRebuild && cameraDevice != null) {
            camHandler?.post { createPreviewSession() }
            return
        }

        if (prev.rawBurstFrames != controls.rawBurstFrames ||
            prev.zslPreBufferEnabled != controls.zslPreBufferEnabled ||
            prev.hdrMode != controls.hdrMode ||
            prev.nightModeSetting != controls.nightModeSetting ||
            prev.longExposureDuration != controls.longExposureDuration
        ) {
            lens?.let { l ->
                if (!currentMode.isVideo && wantsComputationalRawPhoto(l)) {
                    emitPhotoStreamBadge(l)
                }
            }
        }
        applyRepeatingRequest()
    }

    fun updateModeOrFormat(
        mode: CameraMode,
        photoFormat: PhotoCaptureFormat,
        videoPipeline: VideoPipelineMode,
        videoQuality: VideoQualityPreset,
        aspectRatio: AspectRatioMode,
        videoFps: VideoFps,
        videoBitrate: VideoBitrate,
        encoder: VideoEncoderType,
    ) {
        if (isRecording) return
        val needsRebuild = mode != currentMode || photoFormat != currentPhotoFormat ||
            videoPipeline != currentVideoPipeline ||
            (mode.isVideo && (videoQuality != currentVideoQuality || videoFps != currentVideoFps || aspectRatio != currentAspectRatio))
        currentMode = mode
        currentPhotoFormat = photoFormat
        currentVideoPipeline = videoPipeline
        currentVideoQuality = videoQuality
        currentAspectRatio = aspectRatio
        currentVideoFps = videoFps
        currentVideoBitrate = videoBitrate
        currentEncoder = encoder
        glEngine.setVideoMode(mode.isVideo)
        if (mode.isVideo) {
            glEngine.setViewOutsideFrameZoom(1.0f)
        }
        syncMotionPhotoRecorder()
        syncSkinSmoothFallback(currentControls)

        val desiredCamId = currentLens?.let { resolveEffectiveCameraId(it) }
        if (desiredCamId != null && desiredCamId != activeOpenedCameraId) {
            camHandler?.post { openCurrentCamera() }
        } else if (needsRebuild && cameraDevice != null) {
            camHandler?.post { createPreviewSession() }
        } else {
            applyRepeatingRequest()
        }
    }

    fun readRecordingAudioDb(): Float? {
        if (!isRecording) return null
        val amp = try { mediaRecorder?.maxAmplitude ?: 0 } catch (_: Throwable) { 0 }
        if (amp <= 0) return -58f
        val norm = (amp / 32767.0).coerceAtLeast(1e-5)
        return (20.0 * log10(norm)).toFloat().coerceIn(-60f, 0f)
    }

    private fun isViewOutsideFrameActive(): Boolean {
        val lens = currentLens ?: return false
        return !currentMode.isVideo &&
            !lens.isFront &&
            currentControls.viewOutsideFrame &&
            currentControls.zoomRatio in 1.04f..2.25f
    }

    private fun activePreviewHardwareZoom(): Float {
        if (isViewOutsideFrameActive()) return 1.0f
        return currentControls.zoomRatio.coerceAtLeast(1.0f)
    }

    /**
     * Exact display-to-sensor metering coordinate mapper (100% RTL-independent!):
     * Accepts physical LTR normalized screen coordinates (normX: 0=left..1=right, normY: 0=top..1=bottom),
     * accounts for sensor mounting orientation (0/90/180/270), Front camera mirror, AND active preview zoom.
     */
    private fun mapNormalizedViewToSensorRect(
        normX: Float,
        normY: Float,
        chars: CameraCharacteristics,
        isFront: Boolean,
        activeZoom: Float,
        halfFraction: Float = 0.055f,
    ): MeteringRectangle? {
        val sensorRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val nx = normX.coerceIn(0.04f, 0.96f)
        val ny = normY.coerceIn(0.04f, 0.96f)
        val effX = if (isFront) (1f - nx) else nx
        val orient = ((chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) % 360 + 360) % 360

        val rawSensorX: Float
        val rawSensorY: Float
        when (orient) {
            90 -> {
                rawSensorX = ny
                rawSensorY = 1f - effX
            }
            270 -> {
                rawSensorX = 1f - ny
                rawSensorY = effX
            }
            180 -> {
                rawSensorX = 1f - effX
                rawSensorY = 1f - ny
            }
            else -> {
                rawSensorX = effX
                rawSensorY = ny
            }
        }

        val z = activeZoom.coerceAtLeast(1.0f)
        val sx = (0.5f + (rawSensorX - 0.5f) / z).coerceIn(0.02f, 0.98f)
        val sy = (0.5f + (rawSensorY - 0.5f) / z).coerceIn(0.02f, 0.98f)

        val cx = (sx * sensorRect.width()).toInt()
        val cy = (sy * sensorRect.height()).toInt()
        val halfW = (sensorRect.width() * halfFraction / z).toInt().coerceAtLeast(32)
        val halfH = (sensorRect.height() * halfFraction / z).toInt().coerceAtLeast(32)
        val left = (cx - halfW).coerceIn(0, (sensorRect.width() - 2).coerceAtLeast(0))
        val top = (cy - halfH).coerceIn(0, (sensorRect.height() - 2).coerceAtLeast(0))
        val right = (cx + halfW).coerceIn(left + 1, sensorRect.width())
        val bottom = (cy + halfH).coerceIn(top + 1, sensorRect.height())
        return MeteringRectangle(Rect(left, top, right, bottom), MeteringRectangle.METERING_WEIGHT_MAX)
    }

    /**
     * Inverse mapper: transforms sensor active-array coordinates back into physical LTR normalized
     * viewfinder coordinates (0..1) so APU TrackingAF & EyePosition overlays align accurately on screen.
     */
    private fun mapSensorPointToNormalizedView(
        sxPx: Float,
        syPx: Float,
        chars: CameraCharacteristics,
        isFront: Boolean,
        activeZoom: Float,
    ): Pair<Float, Float>? {
        val sensorRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        if (sensorRect.width() <= 0 || sensorRect.height() <= 0) return null
        val z = activeZoom.coerceAtLeast(1.0f)
        val rawSx = 0.5f + ((sxPx / sensorRect.width().toFloat()) - 0.5f) * z
        val rawSy = 0.5f + ((syPx / sensorRect.height().toFloat()) - 0.5f) * z
        val orient = ((chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) % 360 + 360) % 360
        val effX: Float
        val ny: Float
        when (orient) {
            90 -> {
                effX = 1f - rawSy
                ny = rawSx
            }
            270 -> {
                effX = rawSy
                ny = 1f - rawSx
            }
            180 -> {
                effX = 1f - rawSx
                ny = 1f - rawSy
            }
            else -> {
                effX = rawSx
                ny = rawSy
            }
        }
        val nx = if (isFront) (1f - effX) else effX
        if (!nx.isFinite() || !ny.isFinite()) return null
        return nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f)
    }

    private fun mapSensorRectToNormalizedView(
        r: Rect,
        chars: CameraCharacteristics,
        isFront: Boolean,
        activeZoom: Float,
    ): RectF? {
        if (r.width() <= 2 || r.height() <= 2) return null
        val p1 = mapSensorPointToNormalizedView(r.left.toFloat(), r.top.toFloat(), chars, isFront, activeZoom) ?: return null
        val p2 = mapSensorPointToNormalizedView(r.right.toFloat(), r.bottom.toFloat(), chars, isFront, activeZoom) ?: return null
        val left = minOf(p1.first, p2.first).coerceIn(0f, 1f)
        val right = maxOf(p1.first, p2.first).coerceIn(0f, 1f)
        val top = minOf(p1.second, p2.second).coerceIn(0f, 1f)
        val bottom = maxOf(p1.second, p2.second).coerceIn(0f, 1f)
        if (right - left < 0.01f || bottom - top < 0.01f) return null
        return RectF(left, top, right, bottom)
    }

    /**
     * Coupled Tap-to-Focus + Active Spot AE Exposure Metering (+ Native APU Object Tracking ROI when enabled):
     * Actively triggers BOTH AF and AE precapture convergence on the tapped region so tapping
     * a shadowed face naturally raises exposure while tapping a bright sky pulls highlights down.
     */
    fun tapToFocus(normX: Float, normY: Float) {
        camHandler?.post {
            val device = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val chars = characteristics ?: return@post
            val surface = glInputSurface ?: return@post
            val lens = currentLens ?: return@post

            val afRegion = mapNormalizedViewToSensorRect(
                normX = normX,
                normY = normY,
                chars = chars,
                isFront = lens.isFront,
                activeZoom = activePreviewHardwareZoom(),
                halfFraction = 0.060f,
            ) ?: return@post

            // Tight spot AE metering box so MTK 3A adapts brightness decisively to the tapped subject
            val aeRegion = mapNormalizedViewToSensorRect(
                normX = normX,
                normY = normY,
                chars = chars,
                isFront = lens.isFront,
                activeZoom = activePreviewHardwareZoom(),
                halfFraction = 0.048f,
            ) ?: afRegion

            activeAfRegion = afRegion
            activeAeRegion = aeRegion
            faceAutoAeRegion = null
            aeAfLocked = false
            if (currentControls.objectTrackingEnabled) {
                activeTrackingRoiRect = afRegion.rect
            }

            try {
                // Step 1: update repeating request FIRST so AE_REGIONS & Tracking ROI persist immediately
                applyRepeatingRequest()
                // Step 2: send single-shot AF + AE_PRECAPTURE + optional APU Object Tracking ROI registration
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surface)
                    if (activeSessionUsesLiveRaw) rawVideoReader?.surface?.let { addTarget(it) }
                    if (isRecording && activeRecordingIsDirect) mediaRecorder?.surface?.let { addTarget(it) }
                    applyControlsToBuilder(this, forVideo = currentMode.isVideo)
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(afRegion))
                    set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(aeRegion))
                    set(CaptureRequest.CONTROL_AE_LOCK, false)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    if (currentControls.autoExposure) {
                        set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                    }
                    if (currentControls.objectTrackingEnabled) {
                        setVendorRectOrInt4(this, reqKeyMap[K_TRACK_REGION], afRegion.rect)
                        setVendorRectOrInt4(this, reqKeyMap[K_OBJ_REG_ROI], afRegion.rect)
                        setVendorIntFlag(this, reqKeyMap[K_CINE_FOCUS_UNLOCK], 0)
                    }
                }
                session.capture(req.build(), null, camHandler)
            } catch (_: Throwable) {}
        }
    }

    /**
     * Decoupled AE metering point (drags sun-icon exposure metering independently of focus!).
     */
    fun setIndependentMeteringPoint(normX: Float, normY: Float) {
        camHandler?.post {
            val device = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val chars = characteristics ?: return@post
            val surface = glInputSurface ?: return@post
            val lens = currentLens ?: return@post
            val region = mapNormalizedViewToSensorRect(
                normX = normX,
                normY = normY,
                chars = chars,
                isFront = lens.isFront,
                activeZoom = activePreviewHardwareZoom(),
                halfFraction = 0.048f,
            ) ?: return@post
            activeAeRegion = region
            faceAutoAeRegion = null
            applyRepeatingRequest()

            val now = System.currentTimeMillis()
            if (currentControls.autoExposure && !aeAfLocked && now - lastMeteringPulseMs >= 160L) {
                lastMeteringPulseMs = now
                try {
                    val pulse = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        if (activeSessionUsesLiveRaw) rawVideoReader?.surface?.let { addTarget(it) }
                        if (isRecording && activeRecordingIsDirect) mediaRecorder?.surface?.let { addTarget(it) }
                        applyControlsToBuilder(this, forVideo = currentMode.isVideo)
                        set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
                        set(CaptureRequest.CONTROL_AE_LOCK, false)
                        set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                    }
                    session.capture(pulse.build(), null, camHandler)
                } catch (_: Throwable) {}
            }
        }
    }

    /**
     * Long-press AE/AF Lock on tapped point (or unlock back to continuous AF/AE).
     */
    fun setAeAfLock(locked: Boolean, normX: Float? = null, normY: Float? = null) {
        camHandler?.post {
            val device = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val chars = characteristics ?: return@post
            val surface = glInputSurface ?: return@post
            val lens = currentLens ?: return@post

            aeAfLocked = locked
            if (locked && normX != null && normY != null) {
                val region = mapNormalizedViewToSensorRect(
                    normX = normX,
                    normY = normY,
                    chars = chars,
                    isFront = lens.isFront,
                    activeZoom = activePreviewHardwareZoom(),
                    halfFraction = 0.055f,
                )
                if (region != null) {
                    activeAfRegion = region
                    activeAeRegion = region
                    faceAutoAeRegion = null
                }
                try {
                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        if (activeSessionUsesLiveRaw) rawVideoReader?.surface?.let { addTarget(it) }
                        if (isRecording && activeRecordingIsDirect) mediaRecorder?.surface?.let { addTarget(it) }
                        applyControlsToBuilder(this, forVideo = currentMode.isVideo)
                        set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AE_LOCK, true)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    }
                    session.capture(req.build(), null, camHandler)
                } catch (_: Throwable) {}
            } else if (!locked) {
                activeAfRegion = null
                activeAeRegion = null
            }
            applyRepeatingRequest()
        }
    }

    fun clearFocusMetering() {
        camHandler?.post {
            val wasTracking = activeTrackingRoiRect != null
            activeAfRegion = null
            activeAeRegion = null
            activeTrackingRoiRect = null
            aeAfLocked = false
            onTrackingOverlayUpdate(LiveTrackingOverlay())
            if (wasTracking) {
                try {
                    val device = cameraDevice
                    val session = captureSession
                    val surface = glInputSurface
                    if (device != null && session != null && surface != null) {
                        val cancelReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                            applyControlsToBuilder(this, forVideo = currentMode.isVideo)
                            setVendorIntArrayFlag(this, reqKeyMap[K_TRACK_CANCEL], 1)
                            setVendorIntFlag(this, reqKeyMap[K_OBJ_CANCEL], 1)
                            setVendorIntFlag(this, reqKeyMap[K_CINE_FOCUS_UNLOCK], 1)
                        }
                        session.capture(cancelReq.build(), null, camHandler)
                    }
                } catch (_: Throwable) {}
            }
            applyRepeatingRequest()
        }
    }

    private fun resolveVendorKeys(chars: CameraCharacteristics) {
        val reqKeys = try { chars.availableCaptureRequestKeys } catch (_: Throwable) { emptyList() }
        val resKeys = try { chars.availableCaptureResultKeys } catch (_: Throwable) { emptyList() }
        val sessKeys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { chars.availableSessionKeys } catch (_: Throwable) { emptyList() }
        } else emptyList()

        reqKeyMap = reqKeys.associateBy { it.name }
        resKeyMap = resKeys.associateBy { it.name }
        sessKeyMap = sessKeys.associateBy { it.name }

        // Read static vendor feature characteristics once per camera open
        staticAiEnhancementVer = readCharacteristicSummary(chars, "com.xiaomi.camera.supportedfeatures.AIEnhancementVersion")
        staticBokehRelightModes = readCharacteristicSummary(chars, "com.xiaomi.camera.supportedfeatures.bokehRelightModes")
        staticMfnrBokehSupported = readCharacteristicSummary(chars, "com.xiaomi.capabilities.mfnr_bokeh_supported")

        liveProbeCapturedOnce = false
        vendorBeautyEchoedActive = false
        glEngine.setExternalHardwareHistogramActive(false)
        syncSkinSmoothFallback(currentControls)
    }

    private fun readCharacteristicSummary(chars: CameraCharacteristics, keyName: String): String? {
        val key = try { chars.keys.firstOrNull { it.name == keyName } } catch (_: Throwable) { null } ?: return null
        val v = try { chars.get(key) } catch (_: Throwable) { null } ?: return null
        return when (v) {
            is IntArray -> v.joinToString(",")
            is ByteArray -> v.joinToString(",") { (it.toInt() and 0xFF).toString() }
            is FloatArray -> v.joinToString(",") { "%.2f".format(it) }
            else -> v.toString()
        }
    }

    private fun resolveBestVideoFpsRange(targetFps: Int, isLiveRaw: Boolean): Range<Int> {
        val fps = if (isLiveRaw) targetFps.coerceAtMost(30) else targetFps
        if (isLiveRaw) return Range(15.coerceAtMost(fps), fps)
        val avail = characteristics?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        if (avail != null && avail.isNotEmpty()) {
            // 1. Exact locked [fps, fps] (e.g. [60, 60] prevents AE dropping to 1/33s indoor!)
            avail.firstOrNull { it.lower == fps && it.upper == fps }?.let { return it }
            // 2. Highest min-FPS range ending at target fps (e.g. [30, 60] or [24, 60])
            avail.filter { it.upper == fps }.maxByOrNull { it.lower }?.let { return it }
            // 3. Closest supported upper FPS <= target
            avail.filter { it.upper <= fps }.maxByOrNull { it.upper * 100 + it.lower }?.let { return it }
        }
        return Range(fps, fps)
    }

    @Suppress("UNCHECKED_CAST")
    private fun setVendorIntArrayValues(builder: CaptureRequest.Builder, key: CaptureRequest.Key<*>?, values: IntArray): Boolean {
        if (key == null) return false
        try {
            builder.set(key as CaptureRequest.Key<IntArray>, values)
            return true
        } catch (_: Throwable) {}
        return false
    }

    @Suppress("UNCHECKED_CAST")
    private fun setVendorIntArrayFlag(builder: CaptureRequest.Builder, key: CaptureRequest.Key<*>?, value: Int): Boolean {
        if (key == null) return false
        // Confirmed from live rodin HAL dump: availableHfpsModes / videoAinrModes / trackingafMode are int[n] -> int[1]{value} first!
        try {
            builder.set(key as CaptureRequest.Key<IntArray>, intArrayOf(value))
            return true
        } catch (_: Throwable) {}
        return setVendorIntFlag(builder, key, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun setVendorByteArrayFlag(builder: CaptureRequest.Builder, key: CaptureRequest.Key<*>?, value: Byte): Boolean {
        if (key == null) return false
        // Confirmed from live rodin HAL dump: xiaomi.pro.video.histogram.stats.enabled is byte[1]!
        try {
            builder.set(key as CaptureRequest.Key<ByteArray>, byteArrayOf(value))
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<Byte>, value)
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<Int>, value.toInt())
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<IntArray>, intArrayOf(value.toInt()))
            return true
        } catch (_: Throwable) {}
        return false
    }

    @Suppress("UNCHECKED_CAST")
    private fun setVendorIntFlag(builder: CaptureRequest.Builder, key: CaptureRequest.Key<*>?, value: Int): Boolean {
        if (key == null) return false
        try {
            builder.set(key as CaptureRequest.Key<Int>, value)
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<Byte>, value.toByte())
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<ByteArray>, byteArrayOf(value.toByte()))
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<IntArray>, intArrayOf(value))
            return true
        } catch (_: Throwable) {}
        return false
    }

    @Suppress("UNCHECKED_CAST")
    private fun setVendorFloatOrStringFlag(
        builder: CaptureRequest.Builder,
        key: CaptureRequest.Key<*>?,
        floatVal: Float,
        strVal: String,
    ): Boolean {
        if (key == null) return false
        try {
            builder.set(key as CaptureRequest.Key<String>, strVal)
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<Float>, floatVal)
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<FloatArray>, floatArrayOf(floatVal))
            return true
        } catch (_: Throwable) {}
        return setVendorIntFlag(builder, key, (floatVal * 10f).roundToInt())
    }

    @Suppress("UNCHECKED_CAST")
    private fun setVendorRectOrInt4(builder: CaptureRequest.Builder, key: CaptureRequest.Key<*>?, rect: Rect): Boolean {
        if (key == null) return false
        try {
            builder.set(key as CaptureRequest.Key<Rect>, rect)
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<IntArray>, intArrayOf(rect.left, rect.top, rect.right, rect.bottom))
            return true
        } catch (_: Throwable) {}
        try {
            builder.set(key as CaptureRequest.Key<IntArray>, intArrayOf(rect.left, rect.top, rect.width(), rect.height()))
            return true
        } catch (_: Throwable) {}
        return false
    }

    private fun mapApertureToDofLevel(apertureF: Float): Int {
        // Maps f/1.0 (max bokeh = doflevel 15) .. f/16.0 (min bokeh = doflevel 0) smoothly
        val clamped = apertureF.coerceIn(1.0f, 16.0f)
        val norm = 1f - (ln(clamped.toDouble()) / ln(16.0)).toFloat().coerceIn(0f, 1f)
        return (norm * 15f).roundToInt().coerceIn(0, 15)
    }

    private fun clearPerSensorCachedState() {
        latestRepeatingResult = null
        lastAutoAwbGains = null
        lastAutoCcmTransform = null
        lastAutoCctKelvin = 5500
        wbManualAnchorGains = null
        wbManualAnchorCcm = null
        smoothedLiveRawGain = 1.35f
        faceAutoAeRegion = null
        lastDetectedFaceCount = 0
        pendingBurstRefResult = null
    }

    private fun cancelVsdofWatchdog() {
        vsdofFrameWatchdog?.let { camHandler?.removeCallbacks(it) }
        vsdofFrameWatchdog = null
    }

    @SuppressLint("MissingPermission")
    private fun openCurrentCamera(forceBaseLens: Boolean = false, isRetry: Boolean = false) {
        if (currentLens == null) return
        if (!isRetry) cameraOpenRetryCount = 0
        activeAfRegion = null
        activeAeRegion = null
        activeTrackingRoiRect = null
        aeAfLocked = false
        cancelVsdofWatchdog()
        clearPerSensorCachedState()

        val gen = cameraOpenGeneration.incrementAndGet()
        closeSession()

        val oldDevice = cameraDevice
        cameraDevice = null
        if (oldDevice != null) {
            // MediaTek Dimensity 8400-Ultra HAL3 REQUIRES waiting for oldDevice.onClosed() before opening ID=2 / ID=4,
            // otherwise the ISP pipeline allocator immediately rejects the new openCamera() with ERROR_CAMERA_DEVICE (Code 4)!
            cameraClosing = true
            pendingOpenForceBaseLens = forceBaseLens
            cameraCloseWatchdog?.let { camHandler?.removeCallbacks(it) }
            val wd = Runnable {
                if (cameraOpenGeneration.get() == gen && cameraClosing) {
                    cameraClosing = false
                    val fb = pendingOpenForceBaseLens ?: forceBaseLens
                    pendingOpenForceBaseLens = null
                    performOpenCameraNow(gen, fb)
                }
            }
            cameraCloseWatchdog = wd
            camHandler?.postDelayed(wd, 550L)
            try {
                oldDevice.close()
            } catch (_: Throwable) {
                cameraCloseWatchdog?.let { camHandler?.removeCallbacks(it) }
                cameraCloseWatchdog = null
                cameraClosing = false
                pendingOpenForceBaseLens = null
                performOpenCameraNow(gen, forceBaseLens)
            }
            return
        }

        if (cameraClosing) {
            // Another close is already in flight; coalesce into its onClosed callback
            pendingOpenForceBaseLens = forceBaseLens
            return
        }

        performOpenCameraNow(gen, forceBaseLens)
    }

    @SuppressLint("MissingPermission")
    private fun performOpenCameraNow(gen: Int, forceBaseLens: Boolean) {
        if (gen != cameraOpenGeneration.get()) return
        val lens = currentLens ?: return
        val targetCameraId = if (forceBaseLens) lens.cameraId else resolveEffectiveCameraId(lens)
        activeOpenedCameraId = targetCameraId
        vsdofReceivedAnyFrame = false

        // Set sensor-appropriate baseline chroma denoise in live GL preview/video (0 on 1x Photo, stronger on 0.6x UW sc820cs!)
        val isUw = (targetCameraId == "2" || lens.zoomLabel == "0.6x")
        glEngine.setSensorChromaDenoiseBoost(
            when {
                isUw -> 0.48f
                currentMode.isVideo -> 0.16f
                else -> 0.0f
            }
        )

        try {
            val chars = cameraManager.getCameraCharacteristics(targetCameraId)
            characteristics = chars
            resolveVendorKeys(chars)
            cameraManager.openCamera(
                targetCameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (gen != cameraOpenGeneration.get()) {
                            try { camera.close() } catch (_: Throwable) {}
                            return
                        }
                        cameraOpenRetryCount = 0
                        cameraDevice = camera
                        createPreviewSession()
                    }

                    override fun onClosed(camera: CameraDevice) {
                        if (cameraDevice === camera) cameraDevice = null
                        if (cameraClosing) {
                            cameraClosing = false
                            cameraCloseWatchdog?.let { camHandler?.removeCallbacks(it) }
                            cameraCloseWatchdog = null
                            val nextFb = pendingOpenForceBaseLens
                            pendingOpenForceBaseLens = null
                            if (nextFb != null) {
                                // Brief 35ms settle lets MediaTek ISP finish releasing DMA-BUF handles before re-allocating
                                val curGen = cameraOpenGeneration.get()
                                camHandler?.postDelayed({ performOpenCameraNow(curGen, nextFb) }, 35L)
                            }
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        try { camera.close() } catch (_: Throwable) {}
                        if (cameraDevice === camera) cameraDevice = null
                        if (gen == cameraOpenGeneration.get() && cameraOpenRetryCount < 2) {
                            cameraOpenRetryCount++
                            camHandler?.postDelayed({ openCurrentCamera(forceBaseLens = forceBaseLens, isRetry = true) }, 260L)
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        try { camera.close() } catch (_: Throwable) {}
                        if (cameraDevice === camera) cameraDevice = null
                        if (gen != cameraOpenGeneration.get()) return
                        if (!forceBaseLens && targetCameraId != lens.cameraId) {
                            RodinNativeFeatureRegistry.update(
                                RodinFeatureId.VSDOF_ID4,
                                NativeFeatureVerdict.BLOCKED_OR_FAILED,
                                "openCamera(ID=$targetCameraId) failed (err=$error) -> fallback ID=${lens.cameraId}"
                            )
                            onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
                            camHandler?.postDelayed({ openCurrentCamera(forceBaseLens = true, isRetry = true) }, 140L)
                        } else if (cameraOpenRetryCount < 2) {
                            cameraOpenRetryCount++
                            emitStatus("إعادة فتح العدسة تلقائياً (Code $error · محاولة $cameraOpenRetryCount/2)...", isDebugOrInfo = true)
                            camHandler?.postDelayed({ openCurrentCamera(forceBaseLens = forceBaseLens, isRetry = true) }, 280L)
                        } else {
                            emitStatus("خطأ في فتح العدسة (Code $error)")
                        }
                    }
                },
                camHandler
            )
        } catch (e: Exception) {
            if (!forceBaseLens && targetCameraId != lens.cameraId) {
                RodinNativeFeatureRegistry.update(
                    RodinFeatureId.VSDOF_ID4,
                    NativeFeatureVerdict.BLOCKED_OR_FAILED,
                    "openCamera(ID=$targetCameraId) exception: ${e.message}"
                )
                onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
                camHandler?.postDelayed({ openCurrentCamera(forceBaseLens = true, isRetry = true) }, 120L)
            } else {
                emitStatus("تعذر فتح الكاميرا: ${e.message}")
            }
        }
    }

    private fun pickOptimalPreviewStreamSize(forLiveRawAuxiliary: Boolean): Size {
        val chars = characteristics ?: return Size(1920, 1080)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Size(1920, 1080)
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1920, 1080)

        if (forLiveRawAuxiliary) {
            // Compact 4:3 surface so MediaTek 3A/AF/OIS stay locked while RAW_SENSOR carries full sensor RAW!
            return sizes.filter { it.width in 640..1280 }
                .minByOrNull { abs(it.width - 1280) + abs(it.height - 960) }
                ?: sizes.minByOrNull { it.width * it.height }
                ?: Size(1280, 960)
        }

        val isUwCam = activeOpenedCameraId == "2" || currentLens?.zoomLabel == "0.6x"
        return if (currentMode.isVideo) {
            val wantFourThree = currentAspectRatio == AspectRatioMode.RATIO_4_3 || currentAspectRatio == AspectRatioMode.RATIO_1_1
            if (currentVideoPipeline == VideoPipelineMode.GPU_LUT_LOG) {
                val targetLong = currentVideoQuality.longEdge
                val effectiveFps = if (isUwCam) currentVideoFps.fps.coerceAtMost(30) else currentVideoFps.fps
                if (effectiveFps >= 60 && !wantFourThree) {
                    val targetH = when (currentVideoQuality) {
                        VideoQualityPreset.UHD_4K -> 2160
                        VideoQualityPreset.QHD_27K -> 1440
                        VideoQualityPreset.FHD_1080 -> 1080
                        VideoQualityPreset.HD_720 -> 720
                    }
                    val hfpsCandidates = sizes.filter { s ->
                        s.width <= targetLong && s.height <= targetH &&
                            map.getOutputMinFrameDuration(SurfaceTexture::class.java, s) <= 17_500_000L
                    }
                    hfpsCandidates.maxByOrNull { it.width.toLong() * it.height }
                        ?: sizes.filter { it.width <= targetLong && it.height <= targetH }
                            .maxByOrNull { it.width.toLong() * it.height }
                        ?: sizes.minByOrNull { abs(it.width - 1920) + abs(it.height - 1080) }
                        ?: Size(1920, 1080)
                } else if (wantFourThree) {
                    // Full 4:3 sensor readout -> exact 1x Photo wide FOV in Video/Open-Gate (zero forced 16:9 crop!)
                    val capped = sizes.filter {
                        it.width <= targetLong && abs(it.width.toFloat() / it.height - 1.333f) < 0.08f
                    }
                    capped.maxByOrNull { it.width.toLong() * it.height }
                        ?: sizes.filter { it.width <= targetLong }.maxByOrNull { it.width.toLong() * it.height }
                        ?: Size(1440, 1080)
                } else {
                    // Match 16:9 landscape sensor stream cleanly up to targetLong
                    val targetSixteenNine = sizes.filter {
                        it.width <= targetLong && abs(it.width.toFloat() / it.height - 1.778f) < 0.08f
                    }
                    targetSixteenNine.maxByOrNull { it.width.toLong() * it.height }
                        ?: sizes.filter { it.width <= targetLong }.maxByOrNull { it.width.toLong() * it.height }
                        ?: Size(1920, 1080)
                }
            } else {
                val targetAspect = if (wantFourThree) 1.333f else 1.778f
                sizes.filter { it.width in 1280..1920 && abs(it.width.toFloat() / it.height - targetAspect) < 0.10f }
                    .maxByOrNull { it.width * it.height }
                    ?: sizes.filter { it.width in 1280..1920 }.minByOrNull { abs(it.width - 1920) + abs(it.height - 1080) }
                    ?: sizes.first()
            }
        } else {
            val fourThree = sizes.filter { it.width in 1280..2560 && abs(it.width.toFloat() / it.height - 1.333f) < 0.08f }
            fourThree.maxByOrNull { it.width * it.height }
                ?: sizes.filter { it.width in 1280..2048 }.maxByOrNull { it.width * it.height }
                ?: sizes.first()
        }
    }

    private fun pickBestDirectHardwareVideoSize(): Size {
        val map = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val available = map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
        if (available.isEmpty()) return Size(3840, 2160)
        val target = when (currentVideoQuality) {
            VideoQualityPreset.UHD_4K -> Size(3840, 2160)
            VideoQualityPreset.QHD_27K -> Size(2560, 1440)
            VideoQualityPreset.FHD_1080 -> Size(1920, 1080)
            VideoQualityPreset.HD_720 -> Size(1280, 720)
        }
        return available.minByOrNull { abs(it.width - target.width) + abs(it.height - target.height) }
            ?: Size(3840, 2160)
    }

    private fun closeSession() {
        cancelVsdofWatchdog()
        activeSessionUsesLiveRaw = false
        rawVideoSessionGen.incrementAndGet()
        // Synchronous GL flush barrier BEFORE closing rawVideoReader -> 100% eliminates Cinema -> Video native crash!
        glEngine.flushAndDisableRawLiveMode()
        glEngine.setExternalHardwareHistogramActive(false)
        val cancelNativeHandle: Long
        synchronized(rawBurstLock) {
            if (rawBurstActive) {
                inFlightCapturing.set(0)
            }
            rawBurstActive = false
            cancelNativeHandle = nativeBurstRingHandle
            nativeBurstRingHandle = 0L
            rawBurstTimeoutRunnable?.let { camHandler?.removeCallbacks(it) }
            rawBurstTimeoutRunnable = null
            pendingDngResults.clear()
            pendingBurstRefResult = null
        }
        if (cancelNativeHandle != 0L) {
            NativeRawPipeline.cancelBurst(cancelNativeHandle)
        }
        notifyQueueStatus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { extensionSession?.stopRepeating() } catch (_: Throwable) {}
            try { extensionSession?.close() } catch (_: Throwable) {}
            extensionSession = null
            activeExtensionMode = -1
        }
        try { captureSession?.stopRepeating() } catch (_: Throwable) {}
        try { captureSession?.abortCaptures() } catch (_: Throwable) {}
        try { captureSession?.close() } catch (_: Throwable) {}
        captureSession = null
        try { jpegReader?.close() } catch (_: Throwable) {}
        jpegReader = null
        try { nativeRawSurface?.release() } catch (_: Throwable) {}
        nativeRawSurface = null
        val oldRingHandle = nativeRawRingHandle
        nativeRawRingHandle = 0L
        activeNativeRingSummary = ""
        if (oldRingHandle != 0L) {
            // If a detached burst is still developing on computeExecutor, defer destroyRing onto FIFO computeExecutor
            // so the in-flight photo finishes saving cleanly with zero use-after-free!
            if (inFlightDeveloping.get() > 0) {
                computeExecutor.execute { NativeRawPipeline.destroyRing(oldRingHandle) }
            } else {
                NativeRawPipeline.destroyRing(oldRingHandle)
            }
        }
        try { rawVideoReader?.close() } catch (_: Throwable) {}
        rawVideoReader = null
    }

    private fun wantsComputationalRawPhoto(lens: LensInfo): Boolean {
        if (!lens.supportsRaw || lens.maxRawSize == null) return false
        // Native Portrait (BOKEH Ext / ID=4 VSDOF / MiBokeh) & Native ISP/Extension paths run on vendor ISP YUV/JPEG!
        if (currentMode == CameraMode.PORTRAIT) return false
        if (currentPhotoFormat == PhotoCaptureFormat.NATIVE_HDR_EXT ||
            currentPhotoFormat == PhotoCaptureFormat.NATIVE_ISP_SR
        ) return false
        if (currentMode == CameraMode.NIGHT_MFNR || currentMode == CameraMode.LONG_EXPOSURE) return true
        return currentPhotoFormat == PhotoCaptureFormat.XYDRI_RAW_HDR ||
            currentPhotoFormat == PhotoCaptureFormat.XYDRI_SUPER_RES ||
            currentPhotoFormat == PhotoCaptureFormat.RAW_PLUS_JPEG ||
            currentPhotoFormat == PhotoCaptureFormat.PURE_ZERO
    }

    private fun desiredExtensionMode(): Int {
        if (currentMode.isVideo) return -1
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return -1
        return when {
            currentMode == CameraMode.PORTRAIT && currentControls.portraitEngine == PortraitEngineMode.CAMERA2_BOKEH_EXT ->
                CameraExtensionCharacteristics.EXTENSION_BOKEH
            currentMode == CameraMode.PHOTO && currentPhotoFormat == PhotoCaptureFormat.NATIVE_HDR_EXT ->
                CameraExtensionCharacteristics.EXTENSION_HDR
            else -> -1
        }
    }

    private fun emitPhotoStreamBadge(lens: LensInfo) {
        val rawSize = lens.maxRawSize ?: return
        val n = currentControls.rawBurstFrames.coerceIn(
            ManualCameraControls.MIN_RAW_BURST_FRAMES,
            ManualCameraControls.MAX_RAW_BURST_FRAMES
        )
        val zslPrefix = if (currentControls.zslPreBufferEnabled) "ZSL·" else ""
        val hdrBadge = currentControls.hdrMode.badge
        val badge = when {
            currentMode == CameraMode.LONG_EXPOSURE -> "VK LongExp ${currentControls.longExposureDuration.label} (${currentControls.longExposureDuration.targetFrames}F)"
            currentPhotoFormat == PhotoCaptureFormat.PURE_ZERO -> "VK PureZero 1F DNG"
            currentMode == CameraMode.NIGHT_MFNR -> "${zslPrefix}VK Night ${n}F ${rawSize.width}×${rawSize.height}"
            currentPhotoFormat == PhotoCaptureFormat.RAW_PLUS_JPEG -> "${zslPrefix}VK DNG+JPG ${n}F"
            currentPhotoFormat == PhotoCaptureFormat.XYDRI_SUPER_RES -> "${zslPrefix}VK 50MP · $hdrBadge · ${n}F"
            else -> "${zslPrefix}VK 12MP · $hdrBadge · ${n}F"
        }
        onStreamResolutionChanged(badge)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun tryCreateExtensionSession(
        device: CameraDevice,
        surface: Surface,
        lens: LensInfo,
        extMode: Int,
    ): Boolean {
        val camId = activeOpenedCameraId ?: lens.cameraId
        val featureId = if (extMode == CameraExtensionCharacteristics.EXTENSION_BOKEH) {
            RodinFeatureId.BOKEH_EXT
        } else {
            RodinFeatureId.HDR_EXT
        }
        val extName = if (extMode == CameraExtensionCharacteristics.EXTENSION_BOKEH) "BOKEH (id=2)" else "HDR (id=3)"
        val extChars = try {
            cameraManager.getCameraExtensionCharacteristics(camId)
        } catch (e: Throwable) {
            RodinNativeFeatureRegistry.update(featureId, NativeFeatureVerdict.BLOCKED_OR_FAILED, "ID=$camId extChars error: ${e.message}")
            onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
            return false
        }
        if (!extChars.supportedExtensions.contains(extMode)) {
            RodinNativeFeatureRegistry.update(
                featureId,
                NativeFeatureVerdict.BLOCKED_OR_FAILED,
                "ID=$camId does not advertise $extName"
            )
            onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
            return false
        }

        val prevSizes = try {
            extChars.getExtensionSupportedSizes(extMode, SurfaceTexture::class.java).orEmpty()
        } catch (_: Throwable) { emptyList() }
        val jpegSizes = try {
            extChars.getExtensionSupportedSizes(extMode, ImageFormat.JPEG).orEmpty()
        } catch (_: Throwable) { emptyList() }

        val previewSize = prevSizes.filter { it.width in 1280..2560 && abs(it.width.toFloat() / it.height - 1.333f) < 0.08f }
            .maxByOrNull { it.width * it.height }
            ?: prevSizes.maxByOrNull { it.width * it.height }
            ?: pickOptimalPreviewStreamSize(forLiveRawAuxiliary = false)
        val jpegSize = jpegSizes.maxByOrNull { it.width.toLong() * it.height } ?: lens.maxJpegSize

        val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val portraitRotated = sensorOrientation == 90 || sensorOrientation == 270
        glEngine.updateCameraStreamSize(previewSize.width, previewSize.height, portraitRotated)

        val reader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 4).apply {
            setOnImageAvailableListener({ r ->
                val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                try {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    handleIncomingJpeg(bytes, jpegSize, false)
                } finally {
                    img.close()
                }
            }, camHandler)
        }
        jpegReader = reader
        onStreamResolutionChanged("$extName ${jpegSize.width}×${jpegSize.height}")

        val extConfig = ExtensionSessionConfiguration(
            extMode,
            listOf(OutputConfiguration(surface), OutputConfiguration(reader.surface)),
            executor,
            object : CameraExtensionSession.StateCallback() {
                override fun onConfigured(session: CameraExtensionSession) {
                    extensionSession = session
                    activeExtensionMode = extMode
                    RodinNativeFeatureRegistry.update(
                        featureId,
                        NativeFeatureVerdict.WORKING_ACTIVE,
                        "ID=$camId $extName configured (${jpegSize.width}×${jpegSize.height})"
                    )
                    onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
                    applyRepeatingRequest()
                }

                override fun onConfigureFailed(session: CameraExtensionSession) {
                    extensionSession = null
                    activeExtensionMode = -1
                    RodinNativeFeatureRegistry.update(
                        featureId,
                        NativeFeatureVerdict.BLOCKED_OR_FAILED,
                        "ID=$camId $extName onConfigureFailed -> fallback regular session"
                    )
                    onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
                    emitStatus("$extName غير مستجيب على هذه العدسة — التحويل للجلسة العادية", isDebugOrInfo = true)
                    camHandler?.post { createPreviewSession(skipExtension = true) }
                }
            }
        )
        return try {
            device.createExtensionSession(extConfig)
            true
        } catch (e: Throwable) {
            RodinNativeFeatureRegistry.update(featureId, NativeFeatureVerdict.BLOCKED_OR_FAILED, "createExtensionSession threw: ${e.message}")
            onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
            try { reader.close() } catch (_: Throwable) {}
            jpegReader = null
            false
        }
    }

    private fun createPreviewSession(skipExtension: Boolean = false) {
        val device = cameraDevice ?: return
        val surface = glInputSurface ?: return
        val lens = currentLens ?: return
        closeSession()

        // Phase 5C: Try native Camera2 BOKEH (id=2) or HDR (id=3) ExtensionSession first when selected!
        val extMode = if (skipExtension) -1 else desiredExtensionMode()
        if (extMode >= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (tryCreateExtensionSession(device, surface, lens, extMode)) {
                return
            }
        }

        val useLiveRawVideo = currentMode.isVideo &&
            currentVideoPipeline == VideoPipelineMode.RAW_DIRECT_LOG &&
            lens.supportsRaw && lens.maxRawSize != null

        val streamSize = pickOptimalPreviewStreamSize(forLiveRawAuxiliary = useLiveRawVideo)
        val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val portraitRotated = sensorOrientation == 90 || sensorOrientation == 270
        glEngine.updateCameraStreamSize(streamSize.width, streamSize.height, portraitRotated)

        val outputs = ArrayList<OutputConfiguration>()
        outputs.add(OutputConfiguration(surface))

        val isVsdofCam = activeOpenedCameraId != null && activeOpenedCameraId == vsdofStereoCameraId

        if (!currentMode.isVideo) {
            val useRawComp = wantsComputationalRawPhoto(lens)
            val useUltra50 = currentPhotoFormat == PhotoCaptureFormat.ULTRA_50MP &&
                lens.supportsUltraHd50Mp && lens.maxUltraHdSize != null

            if (useRawComp && NativeRawPipeline.isNativeLoaded) {
                val rawSize = lens.maxRawSize!!
                val handle = NativeRawPipeline.createRing(
                    width = rawSize.width,
                    height = rawSize.height,
                    desiredMaxImages = 34,
                    listener = NativeRawPipeline.FrameListener { receivedCount, _, targetCount ->
                        if (targetCount > 1 && receivedCount < targetCount) {
                            onCaptureStageChanged(CaptureStage.HOLD_STILL, receivedCount, targetCount)
                        }
                        if (receivedCount >= targetCount) {
                            camHandler?.post { finalizeRawBurstIfReady(force = false) }
                        }
                    }
                )
                val ringSurface = if (handle != 0L) NativeRawPipeline.getRingSurface(handle) else null
                if (handle != 0L && ringSurface != null) {
                    nativeRawRingHandle = handle
                    nativeRawSurface = ringSurface
                    val cfa = characteristics?.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
                    NativeRawPipeline.setZslPreBuffer(handle, currentControls.zslPreBufferEnabled, cfa, 8)
                    activeNativeRingSummary = NativeRawPipeline.getRingInfoSummary(handle)
                    outputs.add(OutputConfiguration(ringSurface))
                    emitPhotoStreamBadge(lens)
                } else {
                    if (handle != 0L) NativeRawPipeline.destroyRing(handle)
                    try { ringSurface?.release() } catch (_: Throwable) {}
                    activeNativeRingSummary = "Native RAW16 ring failed"
                    emitStatus("تعذر فتح NDK RAW16 Ring — استخدام JPEG")
                    val jpegSize = lens.maxJpegSize
                    onStreamResolutionChanged("${jpegSize.width}×${jpegSize.height}")
                    jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 5).apply {
                        setOnImageAvailableListener({ reader ->
                            val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                            try {
                                val buf = img.planes[0].buffer
                                val bytes = ByteArray(buf.remaining())
                                buf.get(bytes)
                                handleIncomingJpeg(bytes, jpegSize, false)
                            } finally {
                                img.close()
                            }
                        }, camHandler)
                    }
                    outputs.add(OutputConfiguration(jpegReader!!.surface))
                }
            } else {
                val jpegSize = if (useUltra50) lens.maxUltraHdSize!! else lens.maxJpegSize
                val prefix = when {
                    currentMode == CameraMode.PORTRAIT && isVsdofCam -> "ID=4 VSDOF f/${"%.1f".format(currentControls.portraitApertureF)}"
                    currentMode == CameraMode.PORTRAIT -> "MiBokeh f/${"%.1f".format(currentControls.portraitApertureF)}"
                    currentPhotoFormat == PhotoCaptureFormat.NATIVE_ISP_SR -> "ISP SR/MIVI2"
                    currentPhotoFormat == PhotoCaptureFormat.NATIVE_HDR_EXT -> "HDR Fallback"
                    else -> ""
                }
                onStreamResolutionChanged(
                    if (prefix.isNotEmpty()) "$prefix · ${jpegSize.width}×${jpegSize.height}"
                    else "${jpegSize.width}×${jpegSize.height}"
                )

                jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 5).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        try {
                            val buf = img.planes[0].buffer
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            handleIncomingJpeg(bytes, jpegSize, useUltra50)
                        } finally {
                            img.close()
                        }
                    }, camHandler)
                }
                outputs.add(OutputConfiguration(jpegReader!!.surface))
            }
        } else {
            if (useLiveRawVideo) {
                val rawSize = lens.maxRawSize!!
                activeSessionUsesLiveRaw = true
                onStreamResolutionChanged("RAW DirectLog ${rawSize.width}×${rawSize.height}")

                val rawGen = rawVideoSessionGen.incrementAndGet()
                rawVideoReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 6).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = try { reader.acquireLatestImage() } catch (_: Throwable) { null }
                            ?: return@setOnImageAvailableListener
                        if (rawGen != rawVideoSessionGen.get() || !activeSessionUsesLiveRaw) {
                            try { img.close() } catch (_: Throwable) {}
                            return@setOnImageAvailableListener
                        }
                        handleLiveRawVideoFrame(img, rawGen)
                    }, camHandler)
                }
                outputs.add(OutputConfiguration(rawVideoReader!!.surface))
            } else {
                val vbTag = if (currentControls.videoBokehEnabled) " +VBokeh" else ""
                val ainrTag = if (currentControls.videoAinrEnabled) " +AINR" else ""
                val labelSize = if (currentVideoPipeline == VideoPipelineMode.DIRECT_4K_NATIVE) {
                    val ds = pickBestDirectHardwareVideoSize()
                    "4K مباشر ${ds.width}×${ds.height}$vbTag$ainrTag"
                } else {
                    if (currentVideoPipeline == VideoPipelineMode.RAW_DIRECT_LOG && !lens.supportsRaw) {
                        "GPU ${streamSize.width}×${streamSize.height} (بدون RAW)$vbTag$ainrTag"
                    } else {
                        "GPU ${streamSize.width}×${streamSize.height}$vbTag$ainrTag"
                    }
                }
                onStreamResolutionChanged(labelSize)
            }
        }

        try {
            val sessionOpenGen = cameraOpenGeneration.get()
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (sessionOpenGen != cameraOpenGeneration.get()) {
                            try { session.close() } catch (_: Throwable) {}
                            return
                        }
                        captureSession = session
                        applyRepeatingRequest()
                        // Watchdog for ID=4 logical stereo camera: if HAL freezes (0 frames in 1.8s), auto-fallback to ID=0!
                        if (isVsdofCam) {
                            cancelVsdofWatchdog()
                            vsdofReceivedAnyFrame = false
                            val wd = Runnable {
                                if (sessionOpenGen == cameraOpenGeneration.get() && !vsdofReceivedAnyFrame &&
                                    activeOpenedCameraId == vsdofStereoCameraId
                                ) {
                                    RodinNativeFeatureRegistry.update(
                                        RodinFeatureId.VSDOF_ID4,
                                        NativeFeatureVerdict.BLOCKED_OR_FAILED,
                                        "ID=$activeOpenedCameraId stalled (0 frames in 1.8s) -> auto fallback ID=${lens.cameraId}"
                                    )
                                    onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
                                    emitStatus("تجمدت عدسة ID=4 VSDOF — التحويل التلقائي للعدسة الرئيسية", isDebugOrInfo = true)
                                    openCurrentCamera(forceBaseLens = true)
                                }
                            }
                            vsdofFrameWatchdog = wd
                            camHandler?.postDelayed(wd, 1800L)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (sessionOpenGen != cameraOpenGeneration.get()) return
                        if (isVsdofCam) {
                            RodinNativeFeatureRegistry.update(
                                RodinFeatureId.VSDOF_ID4,
                                NativeFeatureVerdict.BLOCKED_OR_FAILED,
                                "ID=$activeOpenedCameraId session onConfigureFailed -> fallback ID=${lens.cameraId}"
                            )
                            onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
                            emitStatus("تعذر تهيئة ID=4 VSDOF — التبديل للعدسة الرئيسية", isDebugOrInfo = true)
                            openCurrentCamera(forceBaseLens = true)
                        } else if (activeSessionUsesLiveRaw) {
                            activeSessionUsesLiveRaw = false
                            currentVideoPipeline = VideoPipelineMode.GPU_LUT_LOG
                            emitStatus("العدسة لا تدعم البث المباشر RAW — تم التبديل تلقائياً إلى GPU / LOG")
                            createPreviewSession()
                        } else {
                            emitStatus("تعذر تهيئة هذه الدقة على العدسة")
                        }
                    }
                }
            )
            // Phase 5C SessionParameters: Video 60fps HFPS + Video AINR + ID=4 VSDOF + APU TrackingAF + Histogram + Optional SDK/MIVI2
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val tpl = if (currentMode.isVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
                    val sessReq = device.createCaptureRequest(tpl)
                    applyPhase5cSessionParams(sessReq, streamSize, useLiveRawVideo, isVsdofCam)
                    config.sessionParameters = sessReq.build()
                } catch (_: Throwable) {}
            }
            device.createCaptureSession(config)
        } catch (e: Exception) {
            emitStatus("خطأ في الجلسة: ${e.message}")
        }
    }

    private fun applyPhase5cSessionParams(
        sessReq: CaptureRequest.Builder,
        streamSize: Size,
        useLiveRawVideo: Boolean,
        isVsdofCam: Boolean,
    ) {
        if (currentMode.isVideo) {
            val isUwCam = activeOpenedCameraId == "2" || currentLens?.zoomLabel == "0.6x"
            val effectiveTargetFps = if (isUwCam) currentVideoFps.fps.coerceAtMost(30) else currentVideoFps.fps
            val fpsRange = resolveBestVideoFpsRange(effectiveTargetFps, useLiveRawVideo)
            sessReq.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            sessKeyMap[K_MTK_HFPS]?.let { key ->
                val hfpsOn = if (!useLiveRawVideo && !isUwCam && effectiveTargetFps >= 60) 1 else 0
                setVendorIntArrayFlag(sessReq, key, hfpsOn)
            }
            if (currentControls.videoAinrEnabled) {
                setVendorIntArrayFlag(sessReq, sessKeyMap[K_MTK_VIDEO_AINR], 1)
            }
            // Probe Xiaomi video RGB histogram specifically inside Video SessionParameters!
            sessKeyMap[K_HIST_ENABLE]?.let { key ->
                setVendorByteArrayFlag(sessReq, key, 1.toByte())
            }
            val wantsVideoLog = currentMode == CameraMode.CINEMA_LOG ||
                glEngine.currentGradeParams().preset.category == FilterCategory.LOG
            if (wantsVideoLog) {
                setVendorByteArrayFlag(sessReq, sessKeyMap[K_VIDEO_LOG] ?: reqKeyMap[K_VIDEO_LOG], 1.toByte())
            }
        }
        if (isVsdofCam) {
            // MTK HAL3 master multi-cam feature mode: 1 = MTK_MULTI_CAM_FEATURE_MODE_VSDOF
            setVendorIntArrayFlag(sessReq, sessKeyMap[K_MULTICAM_MODE] ?: reqKeyMap[K_MULTICAM_MODE], 1)
            setVendorIntArrayFlag(sessReq, sessKeyMap[K_VSDOF_PREVIEW_MODE], 1)
            setVendorIntArrayValues(sessReq, sessKeyMap[K_VSDOF_PREVIEW_SIZE], intArrayOf(streamSize.width, streamSize.height))
            setVendorIntFlag(sessReq, sessKeyMap[K_SESS_BOKEH_MODE], 1)
            setVendorIntFlag(sessReq, sessKeyMap[K_SESS_BOKEH_MD], 1)
            setVendorIntFlag(sessReq, sessKeyMap[K_SESS_BOKEH_ROLE], 1)
        } else if (currentMode == CameraMode.PORTRAIT) {
            setVendorIntFlag(sessReq, sessKeyMap[K_SESS_BOKEH_MODE], 1)
            setVendorIntFlag(sessReq, sessKeyMap[K_SESS_BOKEH_MD], 1)
            setVendorIntFlag(sessReq, sessKeyMap[K_SESS_BOKEH_ROLE], 1)
        }
        if (currentControls.objectTrackingEnabled || currentControls.eyeTrackingEnabled) {
            setVendorIntArrayFlag(sessReq, sessKeyMap[K_TRACK_MODE], 1)
            setVendorIntFlag(sessReq, sessKeyMap[K_OBJ_FEAT_EN], 1)
        }
        if (currentControls.nativeSdkUnlockFlags) {
            setVendorIntFlag(sessReq, reqKeyMap[K_SDK_ENABLED], 1)
            setVendorIntFlag(sessReq, reqKeyMap[K_MIVI2_3RD], 1)
            setVendorIntFlag(sessReq, sessKeyMap[K_SESS_3RD_YUV], 1)
        }
    }

    private fun handleLiveRawVideoFrame(img: android.media.Image, sessionGen: Int) {
        if (sessionGen != rawVideoSessionGen.get() || !activeSessionUsesLiveRaw) {
            try { img.close() } catch (_: Throwable) {}
            return
        }
        if (rawVideoFramesInFlight.incrementAndGet() > 2) {
            rawVideoFramesInFlight.decrementAndGet()
            try { img.close() } catch (_: Throwable) {}
            return
        }
        try {
            val chars = characteristics
            val lens = currentLens
            if (chars == null || lens == null) {
                img.close()
                rawVideoFramesInFlight.decrementAndGet()
                return
            }

            val w = img.width
            val h = img.height
            val plane = img.planes[0]
            val srcBuf = plane.buffer
            val rowStridePixels = plane.rowStride / 2
            val tsNs = img.timestamp

            val res = latestRepeatingResult
            val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
            val whiteLevel = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
            val blackLevel = extractBlackLevel(chars, res)
            val lsc = extractLensShadingData(res)

            // Throttle CPU percentile sampling to 1 of every 8 frames (0.0ms on 7/8 frames -> silky smooth FPS!)
            if ((liveRawFrameCounter++ and 7) == 0) {
                val measuredGain = RawBurstMerger.estimateLiveRawAutoGain(
                    srcBuf, w, h, plane.rowStride, blackLevel, whiteLevel, cfa, lsc
                )
                smoothedLiveRawGain = smoothedLiveRawGain * 0.78f + measuredGain * 0.22f
            }
            val rawGain = kotlin.math.max(extractPostRawGain(res), smoothedLiveRawGain)
            val awb = extractAwbGains(res, currentControls)
            val ccm = extractHardwareCcmColumnMajor(res)
            val rot = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val zoom = currentControls.zoomRatio.coerceAtLeast(1f)

            glEngine.setRawLiveMode(true)
            glEngine.renderLiveRawFrame(
                rawBytes = srcBuf,
                rawW = w,
                rawH = h,
                rowStridePixels = rowStridePixels,
                cfaPattern = cfa,
                blackLevel = blackLevel,
                whiteLevel = whiteLevel,
                rawGain = rawGain,
                awbGains = awb,
                ccmColumnMajor = ccm,
                lensShading = lsc,
                sensorRotation = rot,
                mirrorX = lens.isFront,
                zoomRatio = zoom,
                timestampNs = tsNs,
                onUploadDone = { try { img.close() } catch (_: Throwable) {} },
                onDone = { rawVideoFramesInFlight.decrementAndGet() }
            )
        } catch (_: Throwable) {
            try { img.close() } catch (_: Throwable) {}
            rawVideoFramesInFlight.decrementAndGet()
        }
    }

    private fun extractPostRawGain(res: TotalCaptureResult?): Float {
        val boost = res?.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
        return (boost / 100.0f).coerceIn(1.0f, 8.0f)
    }

    private fun extractBlackLevel(chars: CameraCharacteristics, res: TotalCaptureResult?): Float {
        val bl4 = extractBlackLevel4(chars, res)
        return (bl4[0] + bl4[1] + bl4[2] + bl4[3]) * 0.25f
    }

    private fun extractBlackLevel4(chars: CameraCharacteristics, res: TotalCaptureResult?): FloatArray {
        val dyn = res?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        if (dyn != null && dyn.size >= 4) {
            return floatArrayOf(dyn[0], dyn[1], dyn[2], dyn[3])
        }
        val pat = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        if (pat != null) {
            val arr = IntArray(4)
            pat.copyTo(arr, 0)
            return floatArrayOf(arr[0].toFloat(), arr[1].toFloat(), arr[2].toFloat(), arr[3].toFloat())
        }
        val d = XydriCamXProfile.DEFAULT_BLACK_LEVEL
        return floatArrayOf(d, d, d, d)
    }

    private fun extractAwbGains(res: TotalCaptureResult?, controls: ManualCameraControls): FloatArray {
        if (!controls.wbAuto) {
            val v = computeManualRggb(controls.wbKelvin, controls.wbTint)
            val gAvg = ((v.greenEven + v.greenOdd) * 0.5f).coerceAtLeast(0.1f)
            return floatArrayOf(
                (v.red / gAvg).coerceIn(0.6f, 4.2f),
                1.0f,
                (v.blue / gAvg).coerceIn(0.6f, 4.2f),
            )
        }
        val isMainLyt600 = currentLens?.cameraId == "0" && currentLens?.isFront != true
        // Exact neutral white balance calibration matching LMC 8.3 XydriCamX V3.0 on Sony LYT-600 (R/G=1.008, B/G=0.923)
        val rCal = if (isMainLyt600) 0.992f else 1.0f
        val bCal = if (isMainLyt600) 1.012f else 1.0f

        // 1. Prefer live ISP COLOR_CORRECTION_GAINS FIRST (exact factory-matched pair with COLOR_CORRECTION_TRANSFORM!)
        val gains = res?.get(CaptureResult.COLOR_CORRECTION_GAINS)
        if (gains != null && gains.greenEven > 0.1f && gains.red > 0.1f && gains.blue > 0.1f) {
            val g = (gains.greenEven + gains.greenOdd) * 0.5f
            val rG = gains.red / g
            val bG = gains.blue / g
            val notIdentity = kotlin.math.abs(rG - 1.0f) > 0.04f || kotlin.math.abs(bG - 1.0f) > 0.04f
            if (notIdentity) {
                return floatArrayOf(
                    (rG * rCal).coerceIn(0.8f, 4.0f),
                    1.0f,
                    (bG * bCal).coerceIn(0.8f, 4.0f),
                )
            }
        }
        // 2. Fallback to SENSOR_NEUTRAL_COLOR_POINT when ISP gains are unavailable or identity
        val neutral = res?.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        if (neutral != null && neutral.size >= 3) {
            val r = neutral[0].toFloat()
            val g = neutral[1].toFloat()
            val b = neutral[2].toFloat()
            if (r > 0.05f && g > 0.05f && b > 0.05f) {
                return floatArrayOf(
                    ((g / r) * rCal).coerceIn(0.8f, 4.0f),
                    1.0f,
                    ((g / b) * bCal).coerceIn(0.8f, 4.0f),
                )
            }
        }
        // Per-sensor safe neutral AWB fallback (NEVER apply IMX882 gains to UW sc820cs -> fixes UW pink cast!)
        return if (isMainLyt600) {
            floatArrayOf(
                XydriCamXProfile.FALLBACK_AWB_R,
                XydriCamXProfile.FALLBACK_AWB_G,
                XydriCamXProfile.FALLBACK_AWB_B,
            )
        } else {
            floatArrayOf(1.52f, 1.0f, 1.44f)
        }
    }

    /**
     * Builds the optimal 3x3 Color Correction Matrix for the active sensor:
     * - On main Sony LYT-600 (cameraId="0"): blends 65% exact XydriCamX V3.0 XML CCM (rr=1.68, rg=-0.94, rb=0.258 /
     *   gr=-0.148, gg=1.063, gb=0.086 / br=0.119, bg=-0.914, bb=1.83) with 35% live illuminant-matched hardware
     *   COLOR_CORRECTION_TRANSFORM (exact 1.000 row sums -> pure neutral beige/gray panels with LMC 8.3's rich color
     *   separation while still adapting to warm/cool/mixed indoor lighting).
     * - On ultrawide (ID=2 sc820cs) / front (ID=1 ov20b): uses 100% row-normalized live hardware CCM,
     *   or a neutral non-IMX882 sRGB fallback matrix (never reusing IMX882's high negative-green off-diagonals!).
     */
    private fun extractHardwareCcmColumnMajor(res: TotalCaptureResult?): FloatArray {
        val isMainLyt600 = currentLens?.cameraId == "0" && currentLens?.isFront != true
        val xform = res?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val hw = FloatArray(9)
        var hasValidHw = false
        if (xform != null) {
            var allFinite = true
            for (r in 0..2) {
                for (c in 0..2) {
                    val v = xform.getElement(c, r).toFloat()
                    if (!v.isFinite()) { allFinite = false; break }
                    hw[r * 3 + c] = v
                }
            }
            if (allFinite) {
                val diagOk = hw[0] > 0.5f && hw[4] > 0.5f && hw[8] > 0.5f && hw[0] < 3.5f && hw[4] < 3.5f && hw[8] < 3.5f
                val isIdentity = kotlin.math.abs(hw[0] - 1f) < 0.02f &&
                    kotlin.math.abs(hw[4] - 1f) < 0.02f &&
                    kotlin.math.abs(hw[8] - 1f) < 0.02f &&
                    kotlin.math.abs(hw[1]) < 0.02f && kotlin.math.abs(hw[2]) < 0.02f
                if (diagOk && !isIdentity) {
                    for (r in 0..2) {
                        val sum = hw[r * 3] + hw[r * 3 + 1] + hw[r * 3 + 2]
                        if (sum > 0.25f) {
                            hw[r * 3] /= sum
                            hw[r * 3 + 1] /= sum
                            hw[r * 3 + 2] /= sum
                        }
                    }
                    hasValidHw = true
                }
            }
        }

        val m = FloatArray(9)
        if (isMainLyt600) {
            val ref = XydriCamXProfile.CCM_ROW_MAJOR
            if (hasValidHw) {
                for (i in 0..8) m[i] = hw[i] * 0.35f + ref[i] * 0.65f
            } else {
                System.arraycopy(ref, 0, m, 0, 9)
            }
        } else if (hasValidHw) {
            System.arraycopy(hw, 0, m, 0, 9)
        } else {
            return neutralSecondaryCcmColumnMajor()
        }

        // Exact row-normalization to 1.000000 -> guarantees neutral grays have R==G==B (zero green/magenta cast!)
        for (r in 0..2) {
            val sum = m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2]
            if (sum > 0.25f) {
                m[r * 3] /= sum
                m[r * 3 + 1] /= sum
                m[r * 3 + 2] /= sum
            }
        }
        return floatArrayOf(
            m[0], m[3], m[6],
            m[1], m[4], m[7],
            m[2], m[5], m[8],
        )
    }

    private fun neutralSecondaryCcmColumnMajor(): FloatArray {
        // Gentle row-sum=1.000 neutral sRGB matrix for secondary sensors (UW sc820cs / Front ov20b) when HW CCM is absent
        return floatArrayOf(
             1.28f, -0.06f,  0.02f,
            -0.24f,  1.12f, -0.26f,
            -0.04f, -0.06f,  1.24f,
        )
    }

    private fun fallbackCcmColumnMajor(): FloatArray = floatArrayOf(
        XydriCamXProfile.CCM_ROW_MAJOR[0], XydriCamXProfile.CCM_ROW_MAJOR[3], XydriCamXProfile.CCM_ROW_MAJOR[6],
        XydriCamXProfile.CCM_ROW_MAJOR[1], XydriCamXProfile.CCM_ROW_MAJOR[4], XydriCamXProfile.CCM_ROW_MAJOR[7],
        XydriCamXProfile.CCM_ROW_MAJOR[2], XydriCamXProfile.CCM_ROW_MAJOR[5], XydriCamXProfile.CCM_ROW_MAJOR[8],
    )

    private fun extractLensShadingData(res: TotalCaptureResult?): RawBurstMerger.LensShadingData {
        val map = res?.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            ?: return RawBurstMerger.LensShadingData.IDENTITY
        val cols = map.columnCount
        val rows = map.rowCount
        if (cols <= 0 || rows <= 0 || cols > 64 || rows > 64) {
            return RawBurstMerger.LensShadingData.IDENTITY
        }
        val raw = FloatArray(cols * rows * 4)
        map.copyGainFactors(raw, 0)
        val rgba = FloatArray(cols * rows * 4)
        for (i in 0 until cols * rows) {
            val o = i * 4
            // Camera2 LensShadingMap order is always [R, G_even, G_odd, B] regardless of CFA pattern!
            val r = raw[o].takeIf { it.isFinite() }?.coerceIn(0.5f, 6.0f) ?: 1.0f
            val ge = raw[o + 1].takeIf { it.isFinite() }?.coerceIn(0.5f, 6.0f) ?: 1.0f
            val go = raw[o + 2].takeIf { it.isFinite() }?.coerceIn(0.5f, 6.0f) ?: 1.0f
            val b = raw[o + 3].takeIf { it.isFinite() }?.coerceIn(0.5f, 6.0f) ?: 1.0f
            rgba[o] = r
            rgba[o + 1] = (ge + go) * 0.5f
            rgba[o + 2] = b
            rgba[o + 3] = 1.0f
        }
        // Center-normalize each RGB channel to exact (1.0, 1.0, 1.0) at optical center!
        // Preserves 100% of radial vignetting & corner color shading correction while eliminating MediaTek's +3% center green/cyan AWB shift!
        val cx0 = ((cols - 1) / 2).coerceIn(0, cols - 1)
        val cx1 = (cols / 2).coerceIn(0, cols - 1)
        val cy0 = ((rows - 1) / 2).coerceIn(0, rows - 1)
        val cy1 = (rows / 2).coerceIn(0, rows - 1)
        var sumR = 0f
        var sumG = 0f
        var sumB = 0f
        var cCount = 0
        for (cy in cy0..cy1) {
            for (cx in cx0..cx1) {
                val o = (cy * cols + cx) * 4
                sumR += rgba[o]
                sumG += rgba[o + 1]
                sumB += rgba[o + 2]
                cCount++
            }
        }
        if (cCount > 0) {
            val cR = (sumR / cCount).coerceAtLeast(0.25f)
            val cG = (sumG / cCount).coerceAtLeast(0.25f)
            val cB = (sumB / cCount).coerceAtLeast(0.25f)
            for (i in 0 until cols * rows) {
                val o = i * 4
                rgba[o] = (rgba[o] / cR).coerceIn(0.5f, 5.0f)
                rgba[o + 1] = (rgba[o + 1] / cG).coerceIn(0.5f, 5.0f)
                rgba[o + 2] = (rgba[o + 2] / cB).coerceIn(0.5f, 5.0f)
            }
        }
        return RawBurstMerger.LensShadingData(cols, rows, rgba)
    }

    private fun applyControlsToBuilder(
        builder: CaptureRequest.Builder,
        forVideo: Boolean,
        forStillCapture: Boolean = false,
    ) {
        val c = currentControls
        val lens = currentLens
        val isUwCam = activeOpenedCameraId == "2" || lens?.zoomLabel == "0.6x"

        // Zero Double-Sharpening: let MediaTek 3DNR run cleanly on non-RAW paths, disable aggressive ISP edge ringing!
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        val userGpuSharpness = glEngine.currentGradeParams().sharpness
        builder.set(
            CaptureRequest.EDGE_MODE,
            if (userGpuSharpness > 0.05f || activeSessionUsesLiveRaw) CameraMetadata.EDGE_MODE_OFF
            else CameraMetadata.EDGE_MODE_FAST
        )
        builder.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_HIGH_QUALITY)
        val lscModes = characteristics?.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
        if (lscModes?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true) {
            builder.set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON
            )
        }
        builder.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
        setVendorIntFlag(builder, reqKeyMap[K_DEPURPLE], 1)

        // Anti-banding / LED flicker guard
        val abModes = characteristics?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
        if (abModes != null && abModes.isNotEmpty()) {
            val desiredAb = when (c.antibanding) {
                AntibandingMode.AUTO -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
                AntibandingMode.HZ_50 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
                AntibandingMode.HZ_60 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ
            }
            if (abModes.contains(desiredAb)) {
                builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, desiredAb)
            }
        }

        // Face detection statistics (feeds live face counter & Phase 5A probe)
        val fdModes = characteristics?.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
        if (fdModes != null) {
            val chosenFd = when {
                fdModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL) ->
                    CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
                fdModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) ->
                    CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
                else -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
            }
            builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, chosenFd)
        }

        // Optical Stabilization (OIS = 0.0x crop!) — only set when supported by active camera
        val oisModes = characteristics?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        if (lens?.supportsOis == true && oisModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (c.oisEnabled) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }

        // Electronic Video Stabilization (EIS crops ~1.25x-1.35x!) — strictly OPT-IN so 1x Video preserves wide 24mm FOV!
        if (forVideo && c.videoEisEnabled && !activeSessionUsesLiveRaw) {
            val stabModes = characteristics?.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            val chosenStab = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    stabModes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION) == true ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                stabModes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, chosenStab)
        } else {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        }

        builder.set(
            CaptureRequest.FLASH_MODE,
            if (c.flashTorch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lens != null) {
            val zRange = characteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val requestedZoom = if (zRange != null) c.zoomRatio.coerceIn(zRange.lower, zRange.upper)
            else c.zoomRatio.coerceIn(1f, lens.maxDigitalZoom)

            if (!forVideo && !forStillCapture && isViewOutsideFrameActive()) {
                // Keep 1.0x sensor preview FOV so CinemaGlEngine renders real dimmed outer-frame pixels around 28/35/48mm!
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f)
                glEngine.setViewOutsideFrameZoom(requestedZoom)
            } else {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, requestedZoom)
                if (!forStillCapture) {
                    glEngine.setViewOutsideFrameZoom(1.0f)
                }
            }
        }

        if (c.autoExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            val evRange = characteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val clampedEv = if (evRange != null) c.evCompensation.coerceIn(evRange.lower, evRange.upper) else c.evCompensation
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, aeAfLocked)
            val effectiveAe = activeAeRegion ?: if (c.faceAwareMetering && !forVideo) faceAutoAeRegion else null
            effectiveAe?.let { region ->
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            }
            if (forVideo) {
                val effectiveTargetFps = if (isUwCam) currentVideoFps.fps.coerceAtMost(30) else currentVideoFps.fps
                val fpsRange = resolveBestVideoFpsRange(effectiveTargetFps, activeSessionUsesLiveRaw)
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                reqKeyMap[K_MTK_HFPS]?.let { key ->
                    val hfpsOn = if (!activeSessionUsesLiveRaw && !isUwCam && effectiveTargetFps >= 60) 1 else 0
                    setVendorIntArrayFlag(builder, key, hfpsOn)
                }
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val iso = lens?.let { c.iso.coerceIn(it.isoRange.lower, it.isoRange.upper) } ?: c.iso
            val effectiveFps = if (activeSessionUsesLiveRaw || isUwCam) currentVideoFps.fps.coerceAtMost(30) else currentVideoFps.fps
            val shutter = if (forVideo && c.useShutterAngle) {
                ((c.shutterAngle.degrees.toDouble() / 360.0) * (1_000_000_000.0 / effectiveFps.toDouble())).toLong()
            } else {
                c.shutterSpeedNs
            }
            val clampedShutter = lens?.let { shutter.coerceIn(it.exposureRangeNs.lower, it.exposureRangeNs.upper) } ?: shutter
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedShutter)
        }

        if (c.autoFocus) {
            val afMode = when {
                aeAfLocked -> CameraMetadata.CONTROL_AF_MODE_AUTO
                forVideo -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
            activeAfRegion?.let { region ->
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            val maxF = lens?.minFocusDistance ?: 10f
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, c.focusDistance.coerceIn(0f, maxF))
        }

        if (c.wbAuto) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            // Always restore hardware HIGH_QUALITY color correction when AWB is Auto (prevents stale TRANSFORM_MATRIX / UW pink cast!)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_HIGH_QUALITY)
        } else {
            // Sensor-anchored Manual WB: ALWAYS pair calibrated RggbChannelVector + ColorSpaceTransform -> ZERO green cast!
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, computeManualRggb(c.wbKelvin, c.wbTint))
            builder.set(
                CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                wbManualAnchorCcm ?: lastAutoCcmTransform ?: buildFallbackColorSpaceTransform()
            )
        }

        // --- Phase 5C: 100% Built-in rodin Native Vendor Controls (Zero Bundled ML Models!) ---
        // 1. Live Histogram Probe (byte[1]{1} strictly inside Video requests, matching Xiaomi pro video histogram spec)
        if (!forStillCapture && forVideo) {
            reqKeyMap[K_HIST_ENABLE]?.let { setVendorByteArrayFlag(builder, it, 1.toByte()) }
        }

        // 2. Native Xiaomi / MTK ASD Scene Detection + Lens Smudge ADD (explicitly enables xiaomi.ai.add.enabled=1)
        if (!forStillCapture && !forVideo && c.aiSceneAdvisorEnabled) {
            setVendorIntFlag(builder, reqKeyMap[K_ASD_ENABLE], 1)
            setVendorIntFlag(builder, reqKeyMap[K_ASD_PERIOD], 2)
            setVendorIntArrayFlag(builder, reqKeyMap[K_MTK_ASD_MODE], 1)
            setVendorIntFlag(builder, reqKeyMap[K_LENS_DIRTY_ENABLE], 1)
        }

        // 3. Native Portrait / ID=4 VSDOF / Xiaomi MiBokeh & Relighting / Video Bokeh
        val isVsdofCam = activeOpenedCameraId != null && activeOpenedCameraId == vsdofStereoCameraId
        if (currentMode == CameraMode.PORTRAIT || (forVideo && c.videoBokehEnabled)) {
            val dofLevel = mapApertureToDofLevel(c.portraitApertureF)
            val fStr = "%.1f".format(Locale.US, c.portraitApertureF)
            if (isVsdofCam) {
                setVendorIntArrayFlag(builder, reqKeyMap[K_MULTICAM_MODE], 1)
                setVendorIntArrayFlag(builder, reqKeyMap[K_VSDOF_PREVIEW_MODE], 1)
                setVendorIntArrayFlag(builder, reqKeyMap[K_VSDOF_DOF_LEVEL], dofLevel)
                setVendorIntArrayFlag(builder, reqKeyMap[K_VSDOF_SHAPE], c.portraitBokehShape.halCode)
                setVendorIntArrayFlag(builder, reqKeyMap[K_VSDOF_BRIGHT], c.portraitBokehBrightness.coerceIn(0, 100))
            }
            if (!forVideo) {
                setVendorIntFlag(builder, reqKeyMap[K_MIBOKEH_ENABLE], 1)
                setVendorFloatOrStringFlag(builder, reqKeyMap[K_MIBOKEH_FNUM], c.portraitApertureF, fStr)
                setVendorIntFlag(builder, reqKeyMap[K_BOKEH_MD_MODE], 1)
                setVendorIntFlag(builder, reqKeyMap[K_PORTRAIT_LIGHT], c.portraitLighting.halCode)
                setVendorIntFlag(builder, reqKeyMap[K_AI_SEGMENT], 1)
            } else if (c.videoBokehEnabled) {
                if (lens?.isFront == true) {
                    setVendorIntFlag(builder, reqKeyMap[K_VBOKEH_FRONT], 1)
                    setVendorIntFlag(builder, reqKeyMap[K_VBOKEH_PARAM_FRONT], dofLevel * 6)
                } else {
                    setVendorIntFlag(builder, reqKeyMap[K_VBOKEH_REAR], 1)
                    setVendorIntFlag(builder, reqKeyMap[K_VBOKEH_PARAM_BACK], dofLevel * 6)
                }
            }
        }

        // 4. Native APU Object / Eye Focus Tracking (/vendor/etc/camera/af_track_*.dla & af_detect_*.dla)
        if (!forStillCapture && (c.objectTrackingEnabled || c.eyeTrackingEnabled)) {
            setVendorIntArrayFlag(builder, reqKeyMap[K_TRACK_MODE], 1)
            setVendorIntFlag(builder, reqKeyMap[K_OBJ_FEAT_EN], 1)
            setVendorIntFlag(builder, reqKeyMap[K_OBJ_EN], 1)
            setVendorIntFlag(builder, reqKeyMap[K_OBJ_EYE_EN], if (c.eyeTrackingEnabled) 1 else 0)
            activeTrackingRoiRect?.let { roi ->
                setVendorRectOrInt4(builder, reqKeyMap[K_TRACK_REGION], roi)
                setVendorRectOrInt4(builder, reqKeyMap[K_OBJ_REG_ROI], roi)
            }
        }

        // 5. Native Xiaomi Skin Smoothing / Beauty (/vendor/etc/camera/beauty — strictly Portrait mode only!)
        val skinLvl = if (currentMode == CameraMode.PORTRAIT) c.skinSmoothLevel.coerceIn(0, 100) else 0
        if (skinLvl > 0) {
            setVendorIntFlag(builder, reqKeyMap[K_BEAUTY_MODE], 1)
            setVendorIntFlag(builder, reqKeyMap[K_BEAUTY_SMOOTH], skinLvl)
            setVendorIntFlag(builder, reqKeyMap[K_ALGO_BEAUTY_SMOOTH], skinLvl)
            setVendorFloatOrStringFlag(builder, reqKeyMap[K_BEAUTY_LEVEL], skinLvl.toFloat(), "i:$skinLvl")
            setVendorIntFlag(builder, reqKeyMap[K_BEAUTY_SPOTLESS], (skinLvl / 2).coerceIn(0, 100))
            if (skinLvl >= 20) {
                setVendorIntFlag(builder, reqKeyMap[K_PORTRAIT_REPAIR], 1)
            }
        }

        // 6. Native ISP Super-Res / AIUR (only on native ISP JPEG/YUV path — keeps Sabre 50MP RAW16 100% untouched!)
        val isNativeIspPath = !forVideo && (currentPhotoFormat == PhotoCaptureFormat.NATIVE_ISP_SR ||
            (!wantsComputationalRawPhoto(lens ?: return) && c.zoomRatio >= 1.5f))
        if (isNativeIspPath) {
            setVendorIntFlag(builder, reqKeyMap[K_ISP_SR_EN], 1)
            setVendorIntFlag(builder, reqKeyMap[K_HDR_SR_EN], 1)
            setVendorIntFlag(builder, reqKeyMap[K_QUAD_SR_EN], if (c.zoomRatio >= 2.0f) 1 else 0)
            setVendorIntFlag(builder, reqKeyMap[K_AIUR_EN], 1)
        }

        // 7. Native Video AINR + Native Xiaomi Video Log (probed when CINEMA_LOG or LOG preset is selected)
        if (forVideo) {
            setVendorIntArrayFlag(builder, reqKeyMap[K_MTK_VIDEO_AINR], if (c.videoAinrEnabled) 1 else 0)
            val wantsVideoLog = currentMode == CameraMode.CINEMA_LOG ||
                glEngine.currentGradeParams().preset.category == FilterCategory.LOG
            if (wantsVideoLog) {
                setVendorByteArrayFlag(builder, reqKeyMap[K_VIDEO_LOG], 1.toByte())
            }
        }

        // 8. Native UltraWide LDC (/vendor/etc/camera/ldc/ on 0.6x ID=2)
        if (lens?.zoomLabel == "0.6x" || activeOpenedCameraId == "2") {
            setVendorIntFlag(builder, reqKeyMap[K_UW_LDC], if (c.ultraWideLdcEnabled) 1 else 0)
        }

        // 9. Optional Xiaomi 3rd-party SDK / MIVI2 unlock flags
        if (c.nativeSdkUnlockFlags) {
            setVendorIntFlag(builder, reqKeyMap[K_SDK_ENABLED], 1)
            setVendorIntFlag(builder, reqKeyMap[K_MIVI2_3RD], 1)
        }
    }

    private fun applyRepeatingRequest() {
        val device = cameraDevice ?: return
        val surface = glInputSurface ?: return

        // Camera2 ExtensionSession path (BOKEH id=2 or HDR id=3)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val extSess = extensionSession
            if (extSess != null) {
                try {
                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        if (currentControls.autoExposure) {
                            try { set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentControls.evCompensation) } catch (_: Throwable) {}
                        }
                        if (activeExtensionMode == CameraExtensionCharacteristics.EXTENSION_HDR) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                val zRange = characteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                                val z = if (zRange != null) currentControls.zoomRatio.coerceIn(zRange.lower, zRange.upper)
                                else currentControls.zoomRatio.coerceAtLeast(1f)
                                try { set(CaptureRequest.CONTROL_ZOOM_RATIO, z) } catch (_: Throwable) {}
                            }
                            try { set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) } catch (_: Throwable) {}
                            activeAfRegion?.let { region ->
                                try { set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region)) } catch (_: Throwable) {}
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                val extStrength = when (currentControls.hdrMode) {
                                    HdrMode.OFF -> 0
                                    HdrMode.HDR -> 55
                                    HdrMode.HDR_PLUS -> 80
                                    HdrMode.HDR_PLUS_ENHANCED -> 100
                                }
                                try { set(CaptureRequest.EXTENSION_STRENGTH, extStrength) } catch (_: Throwable) {}
                            }
                        }
                    }
                    extSess.setRepeatingRequest(
                        req.build(),
                        executor,
                        object : CameraExtensionSession.ExtensionCaptureCallback() {
                            override fun onCaptureResultAvailable(
                                session: CameraExtensionSession,
                                request: CaptureRequest,
                                result: TotalCaptureResult,
                            ) {
                                handleRepeatingResult(result)
                            }
                        }
                    )
                } catch (_: Throwable) {}
                return
            }
        }

        val session = captureSession ?: return
        try {
            val tpl = if (currentMode.isVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val req = device.createCaptureRequest(tpl).apply {
                addTarget(surface)
                if (activeSessionUsesLiveRaw) {
                    rawVideoReader?.surface?.let { addTarget(it) }
                } else if (!currentMode.isVideo && currentControls.zslPreBufferEnabled && nativeRawRingHandle != 0L) {
                    // Hybrid Smart ZSL Pre-Buffer (user opted into 20fps continuous RAW pre-ring!)
                    nativeRawSurface?.let { addTarget(it) }
                }
                if (isRecording && activeRecordingIsDirect) mediaRecorder?.surface?.let { addTarget(it) }
                applyControlsToBuilder(this, forVideo = currentMode.isVideo)
            }
            session.setRepeatingRequest(req.build(), telemetryCallback, camHandler)
        } catch (_: Throwable) {}
    }

    private fun parseHardwareHistogramBins(rawValue: Any?): Pair<FloatArray, Float>? {
        val arr: IntArray = when (rawValue) {
            is IntArray -> rawValue
            is ByteArray -> IntArray(rawValue.size) { rawValue[it].toInt() and 0xFF }
            else -> return null
        }
        if (arr.size < 32) return null
        // Xiaomi RGB histogram may be 256 (luma/G) or 768 (R256+G256+B256); average RGB or use direct bins
        val bins256 = IntArray(256)
        if (arr.size >= 768) {
            for (i in 0 until 256) {
                val r = arr[i].coerceAtLeast(0)
                val g = arr[256 + i].coerceAtLeast(0)
                val b = arr[512 + i].coerceAtLeast(0)
                bins256[i] = (r * 21 + g * 72 + b * 7) / 100
            }
        } else {
            val n = arr.size.coerceAtMost(256)
            for (i in 0 until n) {
                val idx = (i * 256) / n
                bins256[idx] += arr[i].coerceAtLeast(0)
            }
        }
        val bins32 = IntArray(32)
        var total = 0L
        var clipped = 0L
        for (i in 0 until 256) {
            val v = bins256[i]
            bins32[i ushr 3] += v
            total += v
            if (i >= 246) clipped += v
        }
        if (total <= 0L) return null
        val maxBin = bins32.maxOrNull()?.coerceAtLeast(1) ?: 1
        val norm = FloatArray(32) { idx -> bins32[idx].toFloat() / maxBin.toFloat() }
        val clipPct = ((clipped * 100.0) / total.toDouble()).toFloat().coerceIn(0f, 100f)
        return norm to clipPct
    }

    private fun readVendorRaw(res: TotalCaptureResult, keyName: String): Any? {
        val key = resKeyMap[keyName] ?: return null
        return try { res.get(key) } catch (_: Throwable) { null }
    }

    private fun readVendorIntValue(res: TotalCaptureResult, keyName: String): Int {
        val v = readVendorRaw(res, keyName) ?: return 0
        return when (v) {
            is Int -> v
            is Byte -> v.toInt()
            is Boolean -> if (v) 1 else 0
            is IntArray -> v.firstOrNull() ?: 0
            is ByteArray -> v.firstOrNull()?.toInt() ?: 0
            is Float -> v.roundToInt()
            else -> 0
        }
    }

    private fun formatVendorVal(v: Any?): String = when (v) {
        null -> "null"
        is ByteArray -> v.contentToString()
        is IntArray -> v.contentToString()
        is FloatArray -> v.contentToString()
        is DoubleArray -> v.contentToString()
        is LongArray -> v.contentToString()
        is Array<*> -> v.contentDeepToString()
        else -> v.toString()
    }

    private fun updateProbePreservingActive(
        id: RodinFeatureId,
        verdict: NativeFeatureVerdict,
        detail: String,
        allowOverwriteActive: Boolean = false,
    ) {
        if (!allowOverwriteActive && verdict != NativeFeatureVerdict.WORKING_ACTIVE && RodinNativeFeatureRegistry.isWorking(id)) {
            return
        }
        RodinNativeFeatureRegistry.update(id, verdict, detail)
    }

    private fun extractRectFromVendorValue(v: Any?): Rect? {
        return when (v) {
            is Rect -> v.takeIf { it.width() > 4 && it.height() > 4 }
            is IntArray -> when {
                v.size >= 4 && v[2] > v[0] && v[3] > v[1] -> Rect(v[0], v[1], v[2], v[3])
                v.size >= 4 && v[2] > 4 && v[3] > 4 -> Rect(v[0], v[1], v[0] + v[2], v[1] + v[3])
                else -> null
            }
            is FloatArray -> when {
                v.size >= 4 && v[2] > v[0] && v[3] > v[1] ->
                    Rect(v[0].roundToInt(), v[1].roundToInt(), v[2].roundToInt(), v[3].roundToInt())
                else -> null
            }
            else -> null
        }
    }

    private fun extractPointFromVendorValue(v: Any?): Pair<Float, Float>? {
        return when (v) {
            is IntArray -> if (v.size >= 2 && (v[0] > 0 || v[1] > 0)) v[0].toFloat() to v[1].toFloat() else null
            is FloatArray -> if (v.size >= 2 && (v[0] > 0f || v[1] > 0f)) v[0] to v[1] else null
            is Rect -> if (v.width() > 0 && v.height() > 0) v.exactCenterX() to v.exactCenterY() else null
            else -> null
        }
    }

    private fun updateFaceAwareAutoAe(res: TotalCaptureResult, now: Long) {
        val faces = try { res.get(CaptureResult.STATISTICS_FACES) } catch (_: Throwable) { null }
        val count = faces?.size ?: 0
        lastDetectedFaceCount = count

        if (!currentControls.faceAwareMetering || currentMode.isVideo || aeAfLocked || activeAeRegion != null || extensionSession != null) {
            if (faceAutoAeRegion != null) {
                faceAutoAeRegion = null
            }
            return
        }

        if (faces == null || faces.isEmpty()) {
            if (faceAutoAeRegion != null && now - lastFaceSeenMs >= 1600L) {
                faceAutoAeRegion = null
                applyRepeatingRequest()
            }
            return
        }

        lastFaceSeenMs = now
        if (now - lastFaceAeUpdateMs < 650L) return
        val sensorRect = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val primary = faces.maxByOrNull { f ->
            val b = f.bounds
            b.width().toLong() * b.height().toLong()
        } ?: return
        val b = primary.bounds
        if (b.width() < 24 || b.height() < 24) return

        // Expand slightly around face for natural skin + background shoulder metering
        val padX = (b.width() * 0.15f).toInt()
        val padY = (b.height() * 0.15f).toInt()
        val left = (b.left - padX).coerceIn(0, (sensorRect.width() - 2).coerceAtLeast(0))
        val top = (b.top - padY).coerceIn(0, (sensorRect.height() - 2).coerceAtLeast(0))
        val right = (b.right + padX).coerceIn(left + 1, sensorRect.width())
        val bottom = (b.bottom + padY).coerceIn(top + 1, sensorRect.height())
        val candidate = Rect(left, top, right, bottom)

        val prevRect = faceAutoAeRegion?.rect
        if (prevRect != null) {
            val dx = abs(candidate.centerX() - prevRect.centerX())
            val dy = abs(candidate.centerY() - prevRect.centerY())
            if (dx < sensorRect.width() * 0.08f && dy < sensorRect.height() * 0.08f) {
                return
            }
        }
        lastFaceAeUpdateMs = now
        faceAutoAeRegion = MeteringRectangle(candidate, 850)
        applyRepeatingRequest()
    }

    private fun updateHonestNativeFeatureProbe(res: TotalCaptureResult) {
        val c = currentControls
        val lens = currentLens ?: return
        val camId = activeOpenedCameraId ?: lens.cameraId
        val chars = characteristics

        // 1. Native ASD Scene Advisor
        val asdScene = readVendorRaw(res, K_ASD_SCENE)
        val asdApplied = readVendorRaw(res, K_ASD_APPLIED)
        val asdAvail = readVendorRaw(res, K_ASD_AVAIL)
        val mtkAsd = readVendorRaw(res, K_MTK_ASD_RES)
        val misdState = readVendorRaw(res, K_MISD_STATE)
        val misdNonSem = readVendorRaw(res, K_MISD_NONSEM)
        if (asdScene != null || asdApplied != null || mtkAsd != null || misdState != null || misdNonSem != null) {
            updateProbePreservingActive(
                RodinFeatureId.NATIVE_ASD,
                NativeFeatureVerdict.WORKING_ACTIVE,
                "ID=$camId scene=${formatVendorVal(asdScene)} applied=${formatVendorVal(asdApplied)} mtk=${formatVendorVal(mtkAsd)} state=${formatVendorVal(misdState)} avail=${formatVendorVal(asdAvail)}"
            )
        } else if (c.aiSceneAdvisorEnabled && !currentMode.isVideo) {
            updateProbePreservingActive(
                RodinFeatureId.NATIVE_ASD,
                NativeFeatureVerdict.DORMANT_IGNORED,
                "Requested asd=1 on ID=$camId; result keys null -> 64x48 PBO fallback"
            )
        }

        // 2. Lens Smudge (ADD)
        val dirtyRaw = readVendorRaw(res, K_LENS_DIRTY)
        val addEnRaw = readVendorRaw(res, K_LENS_DIRTY_ENABLE)
        if (dirtyRaw != null) {
            val dInt = readVendorIntValue(res, K_LENS_DIRTY)
            updateProbePreservingActive(
                RodinFeatureId.LENS_DIRTY,
                NativeFeatureVerdict.WORKING_ACTIVE,
                "ID=$camId addEn=${formatVendorVal(addEnRaw)} lensDirtyDetected=$dInt (${if (dInt > 0) "SMUDGE" else "CLEAN"})"
            )
        } else if (resKeyMap.containsKey(K_LENS_DIRTY)) {
            updateProbePreservingActive(
                RodinFeatureId.LENS_DIRTY,
                NativeFeatureVerdict.DORMANT_IGNORED,
                "ID=$camId addEn=${formatVendorVal(addEnRaw)}, lensDirtyDetected=null"
            )
        }

        // 3. ID=4 VSDOF Stereo
        if (camId == vsdofStereoCameraId) {
            val resDof = readVendorRaw(res, K_VSDOF_RES_DOF)
            val sWarn = readVendorIntValue(res, K_VSDOF_STEREO_WARN)
            val vWarn = readVendorIntValue(res, K_VSDOF_WARN)
            val vWarnRaw = readVendorRaw(res, K_VSDOF_WARN)
            val multiCamMode = readVendorRaw(res, K_MULTICAM_MODE)
            when {
                sWarn > 0 || vWarn > 0 -> RodinNativeFeatureRegistry.update(
                    RodinFeatureId.VSDOF_ID4,
                    NativeFeatureVerdict.BLOCKED_OR_FAILED,
                    "ID=$camId warning (multiCam=${formatVendorVal(multiCamMode)}, stereoWarn=$sWarn, vsdofWarn=$vWarn, dof=${formatVendorVal(resDof)})"
                )
                resDof != null || vWarnRaw != null -> RodinNativeFeatureRegistry.update(
                    RodinFeatureId.VSDOF_ID4,
                    NativeFeatureVerdict.WORKING_ACTIVE,
                    "ID=$camId live · multiCam=${formatVendorVal(multiCamMode)} resultdof=${formatVendorVal(resDof)} warn=0"
                )
                else -> RodinNativeFeatureRegistry.update(
                    RodinFeatureId.VSDOF_ID4,
                    NativeFeatureVerdict.DORMANT_IGNORED,
                    "ID=$camId opened (multiCam=${formatVendorVal(multiCamMode)}), resultdoflevel/warning null"
                )
            }
        }

        // 4. MiBokeh / Relighting
        if (currentMode == CameraMode.PORTRAIT) {
            val miBk = readVendorRaw(res, K_MIBOKEH_ENABLE)
            val fApp = readVendorRaw(res, K_MIBOKEH_FNUM)
            val relight = readVendorRaw(res, K_PORTRAIT_LIGHT)
            val seg = readVendorRaw(res, K_AI_SEGMENT)
            val staticNote = buildString {
                staticMfnrBokehSupported?.let { append(" mfnrBokeh=$it") }
                staticBokehRelightModes?.let { append(" relightModes=$it") }
            }
            if (miBk != null || fApp != null || relight != null || seg != null) {
                updateProbePreservingActive(
                    RodinFeatureId.MIBOKEH_RELIGHT,
                    NativeFeatureVerdict.WORKING_ACTIVE,
                    "ID=$camId mibokeh=${formatVendorVal(miBk)} f=${formatVendorVal(fApp)} light=${formatVendorVal(relight)} seg=${formatVendorVal(seg)}$staticNote"
                )
            } else {
                updateProbePreservingActive(
                    RodinFeatureId.MIBOKEH_RELIGHT,
                    NativeFeatureVerdict.DORMANT_IGNORED,
                    "Sent MiBokeh tags on ID=$camId, result null$staticNote"
                )
            }
        }

        // 5. APU TrackingAF & Eye Track + live viewfinder overlay extraction
        if (c.objectTrackingEnabled || c.eyeTrackingEnabled) {
            val mtkTarget = readVendorRaw(res, K_TRACK_TARGET)
            val mtkNoObj = readVendorIntValue(res, K_TRACK_NOOBJ)
            val mtkTrackMode = readVendorRaw(res, K_TRACK_MODE)
            val miRoi = readVendorRaw(res, K_OBJ_RES_ROI)
            val cineRes = readVendorRaw(res, K_CINE_FOCUS_RES)
            val eyePos = readVendorRaw(res, K_OBJ_EYE_POS)

            val boxRect = extractRectFromVendorValue(miRoi)
                ?: extractRectFromVendorValue(mtkTarget)
                ?: extractRectFromVendorValue(cineRes)
            val eyePt = extractPointFromVendorValue(eyePos)

            val normBox = if (boxRect != null && chars != null) {
                mapSensorRectToNormalizedView(boxRect, chars, lens.isFront, activePreviewHardwareZoom())
            } else null
            val normEye = if (eyePt != null && chars != null) {
                mapSensorPointToNormalizedView(eyePt.first, eyePt.second, chars, lens.isFront, activePreviewHardwareZoom())
            } else null

            val src = when {
                miRoi != null -> "Xiaomi-APU"
                mtkTarget != null -> "MTK-APU"
                cineRes != null -> "CineFocus"
                else -> ""
            }
            onTrackingOverlayUpdate(
                LiveTrackingOverlay(
                    objectBoxNorm = normBox,
                    eyePointNorm = normEye,
                    source = src,
                    noObject = mtkNoObj > 0 && normBox == null,
                )
            )

            if (c.objectTrackingEnabled) {
                if (mtkTarget != null || miRoi != null || cineRes != null) {
                    updateProbePreservingActive(
                        RodinFeatureId.APU_TRACKING_AF,
                        NativeFeatureVerdict.WORKING_ACTIVE,
                        "ID=$camId Active ($src · box=${boxRect != null} noObj=$mtkNoObj)"
                    )
                } else if (activeTrackingRoiRect == null) {
                    updateProbePreservingActive(
                        RodinFeatureId.APU_TRACKING_AF,
                        NativeFeatureVerdict.NOT_TESTED,
                        "ID=$camId mode=${formatVendorVal(mtkTrackMode)} — tap subject to register ROI"
                    )
                } else {
                    updateProbePreservingActive(
                        RodinFeatureId.APU_TRACKING_AF,
                        NativeFeatureVerdict.DORMANT_IGNORED,
                        "ID=$camId ROI sent (mode=${formatVendorVal(mtkTrackMode)}), target/ResultROI null"
                    )
                }
            }
            if (c.eyeTrackingEnabled) {
                if (eyePos != null) {
                    updateProbePreservingActive(
                        RodinFeatureId.APU_EYE_TRACK,
                        NativeFeatureVerdict.WORKING_ACTIVE,
                        "ID=$camId EyePosition live (${formatVendorVal(eyePos)})"
                    )
                } else if (lastDetectedFaceCount == 0) {
                    updateProbePreservingActive(
                        RodinFeatureId.APU_EYE_TRACK,
                        NativeFeatureVerdict.NOT_TESTED,
                        "ID=$camId eyeEnable=1 sent — point at face (faces=0)"
                    )
                } else {
                    updateProbePreservingActive(
                        RodinFeatureId.APU_EYE_TRACK,
                        NativeFeatureVerdict.DORMANT_IGNORED,
                        "ID=$camId faces=$lastDetectedFaceCount, EyePosition null"
                    )
                }
            }
        }

        // 6. Native Beauty (/vendor/etc/camera/beauty) — strictly scoped to Portrait mode!
        if (currentMode == CameraMode.PORTRAIT && c.skinSmoothLevel > 0) {
            val s1 = readVendorIntValue(res, K_BEAUTY_SMOOTH)
            val s2 = readVendorIntValue(res, K_ALGO_BEAUTY_SMOOTH)
            val bMode = readVendorIntValue(res, K_BEAUTY_MODE)
            val echoed = (s1 > 0 || s2 > 0 || bMode > 0)
            vendorBeautyEchoedActive = echoed
            syncSkinSmoothFallback(c)
            if (echoed) {
                updateProbePreservingActive(
                    RodinFeatureId.NATIVE_BEAUTY,
                    NativeFeatureVerdict.WORKING_ACTIVE,
                    "ID=$camId HAL echoed smooth=$s1/$s2 mode=$bMode"
                )
            } else {
                updateProbePreservingActive(
                    RodinFeatureId.NATIVE_BEAUTY,
                    NativeFeatureVerdict.DORMANT_IGNORED,
                    "ID=$camId HAL beauty null/0 -> Portrait GLSL/Vulkan bilateral (${c.skinSmoothLevel}%)"
                )
            }
        } else {
            syncSkinSmoothFallback(c)
        }

        // 7. Native ISP SR / AIUR
        if (!currentMode.isVideo && currentPhotoFormat == PhotoCaptureFormat.NATIVE_ISP_SR) {
            val sr = readVendorRaw(res, K_ISP_SR_EN)
            val hdrSr = readVendorRaw(res, K_HDR_SR_EN)
            val aiur = readVendorRaw(res, K_AIUR_EN)
            val aiVer = staticAiEnhancementVer?.let { " ver=$it" } ?: ""
            if (sr != null || hdrSr != null || aiur != null) {
                updateProbePreservingActive(
                    RodinFeatureId.ISP_SR_AIUR,
                    NativeFeatureVerdict.WORKING_ACTIVE,
                    "ID=$camId sr=${formatVendorVal(sr)} hdrSr=${formatVendorVal(hdrSr)} aiur=${formatVendorVal(aiur)}$aiVer"
                )
            } else {
                updateProbePreservingActive(
                    RodinFeatureId.ISP_SR_AIUR,
                    NativeFeatureVerdict.DORMANT_IGNORED,
                    "Sent SR/AIUR tags on ID=$camId, result null$aiVer"
                )
            }
        }

        // 8. Video AINR
        if (currentMode.isVideo && c.videoAinrEnabled) {
            val ainr = readVendorRaw(res, K_MTK_VIDEO_AINR)
            val ainrInt = readVendorIntValue(res, K_MTK_VIDEO_AINR)
            if (ainr != null && ainrInt > 0) {
                updateProbePreservingActive(
                    RodinFeatureId.VIDEO_AINR,
                    NativeFeatureVerdict.WORKING_ACTIVE,
                    "ID=$camId videoAinrModes=${formatVendorVal(ainr)} active"
                )
            } else {
                updateProbePreservingActive(
                    RodinFeatureId.VIDEO_AINR,
                    NativeFeatureVerdict.DORMANT_IGNORED,
                    "Requested videoAinrModes=1 on ID=$camId, result=${formatVendorVal(ainr)}"
                )
            }
        }

        // 9. UltraWide LDC
        if (lens.zoomLabel == "0.6x" || camId == "2") {
            val ldc = readVendorRaw(res, K_UW_LDC)
            if (ldc != null) {
                updateProbePreservingActive(
                    RodinFeatureId.ULTRAWIDE_LDC,
                    NativeFeatureVerdict.WORKING_ACTIVE,
                    "ID=$camId ultraWideDistortionLevel=${formatVendorVal(ldc)}"
                )
            } else {
                updateProbePreservingActive(
                    RodinFeatureId.ULTRAWIDE_LDC,
                    NativeFeatureVerdict.DORMANT_IGNORED,
                    "Requested LDC=${if (c.ultraWideLdcEnabled) 1 else 0} on ID=$camId, result null"
                )
            }
        }

        // 10. Video Log & ISP Histogram RGB (Video-scoped) & SDK Flags
        if (currentMode.isVideo) {
            val wantsVideoLog = currentMode == CameraMode.CINEMA_LOG ||
                glEngine.currentGradeParams().preset.category == FilterCategory.LOG
            val vLog = readVendorRaw(res, K_VIDEO_LOG)
            if (vLog != null && readVendorIntValue(res, K_VIDEO_LOG) > 0) {
                updateProbePreservingActive(
                    RodinFeatureId.VIDEO_LOG,
                    NativeFeatureVerdict.WORKING_ACTIVE,
                    "ID=$camId video.log.enabled=${formatVendorVal(vLog)}"
                )
            } else if (wantsVideoLog) {
                updateProbePreservingActive(
                    RodinFeatureId.VIDEO_LOG,
                    NativeFeatureVerdict.DORMANT_IGNORED,
                    "ID=$camId requested log=1, result=${formatVendorVal(vLog)}"
                )
            } else {
                updateProbePreservingActive(
                    RodinFeatureId.VIDEO_LOG,
                    NativeFeatureVerdict.NOT_TESTED,
                    "Switch to CINEMA LOG / Log preset in Video to probe"
                )
            }
        }
        val histRgb = readVendorRaw(res, K_HIST_RGB)
        val histEn = readVendorRaw(res, K_HIST_ENABLE)
        if (histRgb != null) {
            updateProbePreservingActive(
                RodinFeatureId.ISP_HISTOGRAM_RGB,
                NativeFeatureVerdict.WORKING_ACTIVE,
                "ID=$camId histEn=${formatVendorVal(histEn)} histRgb=OK (${if (currentMode.isVideo) "VIDEO" else "PHOTO"})"
            )
        } else if (currentMode.isVideo) {
            updateProbePreservingActive(
                RodinFeatureId.ISP_HISTOGRAM_RGB,
                NativeFeatureVerdict.DORMANT_IGNORED,
                "VIDEO ID=$camId histEn=${formatVendorVal(histEn)} histRgb=null -> GL PBO fallback"
            )
        } else {
            updateProbePreservingActive(
                RodinFeatureId.ISP_HISTOGRAM_RGB,
                NativeFeatureVerdict.NOT_TESTED,
                "Switch to VIDEO to probe histogram.stats.rgb (ID=$camId histEn=${formatVendorVal(histEn)})"
            )
        }
        if (c.nativeSdkUnlockFlags) {
            val sdk = readVendorRaw(res, K_SDK_ENABLED)
            val m3 = readVendorRaw(res, K_MIVI2_3RD)
            updateProbePreservingActive(
                RodinFeatureId.SDK_MIVI2,
                if (sdk != null || m3 != null) NativeFeatureVerdict.WORKING_ACTIVE else NativeFeatureVerdict.DORMANT_IGNORED,
                "ID=$camId sdk=${formatVendorVal(sdk)} miui3rd=${formatVendorVal(m3)}"
            )
        }

        onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
    }

    private fun handleRepeatingResult(res: TotalCaptureResult) {
        latestRepeatingResult = res
        if (!vsdofReceivedAnyFrame && activeOpenedCameraId == vsdofStereoCameraId) {
            vsdofReceivedAnyFrame = true
            cancelVsdofWatchdog()
        }
        val now = System.currentTimeMillis()
        val iso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
        val expNs = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L

        // Adaptive luma-preserving GL chroma denoise for 0.6x UW (sc820cs) & high-ISO Video/Cinema (0 on 1x Photo!)
        val isUwCam = activeOpenedCameraId == "2" || currentLens?.zoomLabel == "0.6x"
        val isoBoost = ((iso - 400).coerceAtLeast(0) / 2400f).coerceIn(0f, 0.40f)
        glEngine.setSensorChromaDenoiseBoost(
            when {
                isUwCam -> (0.45f + isoBoost).coerceAtMost(0.85f)
                currentMode.isVideo -> (0.14f + isoBoost * 1.15f).coerceAtMost(0.72f)
                else -> 0.0f
            }
        )

        // Continuously snapshot live valid AWB gains + CCM whenever AWB is Auto -> zero green cast when user turns AWB Off!
        if (currentControls.wbAuto) {
            val g = res.get(CaptureResult.COLOR_CORRECTION_GAINS)
            if (g != null && g.red > 0.35f && g.greenEven > 0.35f && g.greenOdd > 0.35f && g.blue > 0.35f) {
                val gAvg = ((g.greenEven + g.greenOdd) * 0.5f).coerceAtLeast(0.1f)
                val rn = (g.red / gAvg).coerceIn(0.75f, 4.2f)
                val bn = (g.blue / gAvg).coerceIn(0.75f, 4.2f)
                if (abs(rn - 1f) > 0.04f || abs(bn - 1f) > 0.04f) {
                    val prev = lastAutoAwbGains
                    lastAutoAwbGains = if (prev != null) {
                        RggbChannelVector(prev.red * 0.7f + rn * 0.3f, 1.0f, 1.0f, prev.blue * 0.7f + bn * 0.3f)
                    } else {
                        RggbChannelVector(rn, 1.0f, 1.0f, bn)
                    }
                }
            }
            val xform = res.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            if (xform != null) {
                val d0 = xform.getElement(0, 0).toFloat()
                val d4 = xform.getElement(1, 1).toFloat()
                val d8 = xform.getElement(2, 2).toFloat()
                if (d0 in 0.5f..3.5f && d4 in 0.5f..3.5f && d8 in 0.5f..3.5f) {
                    lastAutoCcmTransform = xform
                }
            }
            val cctRaw = readVendorIntValue(res, K_MTK_CCT).takeIf { it in 2200..9000 }
                ?: readVendorIntValue(res, K_MI_CCT).takeIf { it in 2200..9000 }
            if (cctRaw != null) {
                lastAutoCctKelvin = cctRaw
            }
        }

        // Rolling ZSL pre-buffer metadata attachment (keeps ISO/shutter synced on every buffered RAW16 frame!)
        val ringH = nativeRawRingHandle
        if (currentControls.zslPreBufferEnabled && !rawBurstActive && ringH != 0L && !currentMode.isVideo) {
            val ts = res.get(CaptureResult.SENSOR_TIMESTAMP)
            if (ts != null && ts > 0L) {
                NativeRawPipeline.attachCaptureResult(
                    ringH, ts, iso.coerceAtLeast(100), expNs.coerceAtLeast(8_000_000L), false
                )
            }
        }

        // Face-aware automatic AE weighting
        updateFaceAwareAutoAe(res, now)

        // Live runtime vendor-tag probe + honest Phase 5C verification matrix (first frame + every 1.2s)
        if (!liveProbeCapturedOnce || now - lastLiveProbeMs >= 1200L) {
            liveProbeCapturedOnce = true
            lastLiveProbeMs = now
            currentLens?.let { lens ->
                SensorInspector.recordLiveCaptureResultProbe(
                    cameraId = activeOpenedCameraId ?: lens.cameraId,
                    result = res,
                    modeLabel = currentMode.name,
                )
            }
            updateHonestNativeFeatureProbe(res)
        }

        // Hardware ISP histogram fast path (zero GL readback if rodin HAL populates xiaomi.histogram.stats.rgb!)
        val histKey = resKeyMap[K_HIST_RGB]
        if (currentControls.showHistogram && histKey != null && now - lastHardwareHistMs >= 180L) {
            lastHardwareHistMs = now
            val rawHist = try { res.get(histKey) } catch (_: Throwable) { null }
            val parsed = parseHardwareHistogramBins(rawHist)
            if (parsed != null) {
                glEngine.setExternalHardwareHistogramActive(true)
                onHardwareHistogram(parsed.first, parsed.second, "ISP-HW")
            } else {
                glEngine.setExternalHardwareHistogramActive(false)
            }
        }

        // Smart Night recommendation + Native Xiaomi/MTK ASD Scene Signals + Lens Smudge + ZSL count
        if (now - lastSceneEvalMs >= 450L) {
            lastSceneEvalMs = now
            val autoNight = iso >= 2000 && expNs >= 45_000_000L
            autoNightRecommended = autoNight
            val zslCount = if (ringH != 0L && currentControls.zslPreBufferEnabled) {
                NativeRawPipeline.getZslBufferedCount(ringH)
            } else 0
            val focusDiopters = res.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
            val signals = AiSceneAdvisor.HalSceneSignals(
                faceCount = lastDetectedFaceCount,
                iso = iso.coerceAtLeast(50),
                exposureNs = expNs.coerceAtLeast(1_000_000L),
                focusDiopters = focusDiopters,
                zoomRatio = currentControls.zoomRatio,
                asdSceneCode = readVendorIntValue(res, K_ASD_SCENE),
                asdSceneApplied = readVendorIntValue(res, K_ASD_APPLIED),
                asdMoonDetected = readVendorIntValue(res, K_ASD_MOON) > 0,
                asdDocumentDetected = readVendorIntValue(res, K_ASD_DOC) > 0,
                asdFireworksDetected = readVendorIntValue(res, K_ASD_FIREWORKS) > 0,
                asdIndoorDetected = readVendorIntValue(res, K_ASD_INDOOR) > 0,
                misdNonSemanticScene = readVendorIntValue(res, K_MISD_NONSEM),
                misdStateScene = readVendorIntValue(res, K_MISD_STATE),
                misdSuperNightMode = readVendorIntValue(res, K_MISD_SNIGHT),
                misdUltraWideRecommended = readVendorIntValue(res, K_MISD_UW_REC) > 0,
                mtkAsdSceneCode = readVendorIntValue(res, K_MTK_ASD_RES),
                lensDirtyDetected = readVendorIntValue(res, K_LENS_DIRTY) > 0,
            )
            onSceneSignalsUpdate(signals, autoNight, zslCount, SensorInspector.buildCompactLiveProbeSummary())
        }

        if (now - lastThermalPollMs >= 1000L) {
            lastThermalPollMs = now
            onThermalOrFaceUpdate(readThermalStatus(), lastDetectedFaceCount)
        }

        if (now - lastTelemetryMs < 200L) return
        lastTelemetryMs = now
        onTelemetry(iso, expNs)
    }

    private val telemetryCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            handleRepeatingResult(res)
        }
    }

    // --- Photo Capture (Phase 5C: Camera2 Extensions + Native VSDOF/ISP + Zero-Copy Vulkan 1.3 Q1/2 Sabre) ---
    fun capturePhoto() {
        val device = cameraDevice ?: return
        val lens = currentLens ?: return
        if (currentMode.isVideo) return

        // Instant zero-lag postview thumbnail from live GL surface (<15ms, no waiting for 50MP merge!)
        glEngine.captureInstantPostview { bmp -> onInstantPostview(bmp) }

        // Native Camera2 ExtensionSession capture (BOKEH id=2 or HDR id=3)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val extSess = extensionSession
            if (extSess != null) {
                try {
                    val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        set(CaptureRequest.JPEG_QUALITY, 99.toByte())
                        set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                        if (currentControls.autoExposure) {
                            try { set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentControls.evCompensation) } catch (_: Throwable) {}
                        }
                        if (activeExtensionMode == CameraExtensionCharacteristics.EXTENSION_HDR) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                val zRange = characteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                                val z = if (zRange != null) currentControls.zoomRatio.coerceIn(zRange.lower, zRange.upper)
                                else currentControls.zoomRatio.coerceAtLeast(1f)
                                try { set(CaptureRequest.CONTROL_ZOOM_RATIO, z) } catch (_: Throwable) {}
                            }
                            activeAfRegion?.let { region ->
                                try { set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region)) } catch (_: Throwable) {}
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                val extStrength = when (currentControls.hdrMode) {
                                    HdrMode.OFF -> 0
                                    HdrMode.HDR -> 55
                                    HdrMode.HDR_PLUS -> 80
                                    HdrMode.HDR_PLUS_ENHANCED -> 100
                                }
                                try { set(CaptureRequest.EXTENSION_STRENGTH, extStrength) } catch (_: Throwable) {}
                            }
                        }
                        jpegReader?.surface?.let { addTarget(it) }
                    }
                    onCaptureStageChanged(CaptureStage.HOLD_STILL, 0, 1)
                    extSess.capture(
                        req.build(),
                        executor,
                        object : CameraExtensionSession.ExtensionCaptureCallback() {
                            override fun onCaptureProcessStarted(session: CameraExtensionSession, request: CaptureRequest) {
                                onBurstCollectedHaptic()
                                onCaptureStageChanged(CaptureStage.PROCESSING, 1, 1)
                            }

                            override fun onCaptureSequenceCompleted(session: CameraExtensionSession, sequenceId: Int) {
                                onCaptureStageChanged(CaptureStage.IDLE, 0, 0)
                            }

                            override fun onCaptureFailed(session: CameraExtensionSession, request: CaptureRequest) {
                                onCaptureStageChanged(CaptureStage.IDLE, 0, 0)
                                emitStatus("فشل التقاط الامتداد الأصلي (Extension Capture Failed)")
                            }
                        }
                    )
                } catch (e: Exception) {
                    onCaptureStageChanged(CaptureStage.IDLE, 0, 0)
                    emitStatus("تعذر التقاط الامتداد: ${e.message}")
                }
                return
            }
        }

        val session = captureSession ?: return

        try {
            if (wantsComputationalRawPhoto(lens) && nativeRawRingHandle != 0L && nativeRawSurface != null) {
                triggerMultiFrameRawCapture(device, session)
                return
            }

            val sensorOrientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            if (currentMode == CameraMode.NIGHT_MFNR) {
                synchronized(mfnrLock) {
                    mfnrFrames.forEach { it.recycle() }
                    mfnrFrames.clear()
                    mfnrTargetCount = 4
                }
                val burst = List(4) {
                    device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        applyControlsToBuilder(this, forVideo = false, forStillCapture = true)
                        set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                        set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                        jpegReader?.surface?.let { addTarget(it) }
                    }.build()
                }
                emitStatus("جاري التقاط ودمج 4 إطارات...", isDebugOrInfo = true)
                session.captureBurst(burst, null, camHandler)
                return
            }

            synchronized(mfnrLock) { mfnrTargetCount = 0 }

            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            applyControlsToBuilder(req, forVideo = false, forStillCapture = true)
            req.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            req.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)

            val useUltra50 = currentPhotoFormat == PhotoCaptureFormat.ULTRA_50MP && lens.supportsUltraHd50Mp
            if (useUltra50 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                req.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }
            jpegReader?.surface?.let { req.addTarget(it) }
            session.capture(req.build(), null, camHandler)
        } catch (e: Exception) {
            emitStatus("تعذر الالتقاط: ${e.message}")
        }
    }

    private fun triggerMultiFrameRawCapture(device: CameraDevice, session: CameraCaptureSession, waitedForAf: Boolean = false) {
        val chars = characteristics ?: return
        val lens = currentLens ?: return
        val rawSize = lens.maxRawSize ?: return
        val ringHandle = nativeRawRingHandle
        val rawSurface = nativeRawSurface ?: return
        if (ringHandle == 0L) return

        // Enforce 2-in-flight concurrency cap (Shot #1 developing on Vulkan Queue #1 + Shot #2 capturing!)
        if (inFlightCapturing.get() + inFlightDeveloping.get() >= MAX_IN_FLIGHT_BURSTS) {
            emitStatus("طابور المعالجة ممتلئ (2/2) — انتظر لحظة...", isDebugOrInfo = true)
            return
        }

        val baseRes = latestRepeatingResult
        // AF Convergence Guard: if autofocus is mid-scan when user taps shutter, wait 180ms for lock!
        if (!waitedForAf && currentControls.autoFocus && !aeAfLocked) {
            val afState = baseRes?.get(CaptureResult.CONTROL_AF_STATE)
            if (afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN ||
                afState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN
            ) {
                emitStatus("تثبيت الفوكس...", isDebugOrInfo = true)
                camHandler?.postDelayed({
                    val d = cameraDevice ?: return@postDelayed
                    val s = captureSession ?: return@postDelayed
                    triggerMultiFrameRawCapture(d, s, waitedForAf = true)
                }, 180L)
                return
            }
        }

        val isLongExposure = currentMode == CameraMode.LONG_EXPOSURE
        val isPureZero = !isLongExposure && currentPhotoFormat == PhotoCaptureFormat.PURE_ZERO
        val explicitNight = currentMode == CameraMode.NIGHT_MFNR ||
            currentControls.nightModeSetting == NightModeSetting.MAX
        val isNight = !isLongExposure && !isPureZero && (
            explicitNight ||
                (currentControls.nightModeSetting == NightModeSetting.AUTO && autoNightRecommended)
            )
        val hdrMode = currentControls.hdrMode
        val tripodNow = isTripodStable
        val isSabreSuperRes = !explicitNight && !isLongExposure && !isPureZero &&
            currentPhotoFormat == PhotoCaptureFormat.XYDRI_SUPER_RES

        // Honor user's exact 2F..32F frame count across HDR / HDR+ / HDR+ Enhanced (zero silent overrides!)
        val requestedRawFrames = when {
            isPureZero -> 1
            isLongExposure -> currentControls.longExposureDuration.targetFrames
            isNight -> if (tripodNow) max(currentControls.rawBurstFrames, 24) else currentControls.rawBurstFrames
            hdrMode == HdrMode.OFF -> 1
            else -> currentControls.rawBurstFrames
        }
        val (frameCount, throttleNote) = if (isPureZero || (!isNight && !isLongExposure && hdrMode == HdrMode.OFF)) {
            1 to null
        } else {
            computeEffectiveBurstFrames(requestedRawFrames)
        }

        val hdrPlusFlag = when {
            isPureZero || isLongExposure -> false
            isNight -> true
            hdrMode != HdrMode.OFF -> true
            else -> false
        }
        val hdrLtmStrength = when {
            isPureZero || isLongExposure -> 0.0f
            isNight -> 0.95f
            hdrMode == HdrMode.OFF -> 0.0f
            hdrMode == HdrMode.HDR -> 0.42f
            hdrMode == HdrMode.HDR_PLUS -> 0.72f // verified v14.0.1 baseline!
            hdrMode == HdrMode.HDR_PLUS_ENHANCED -> 1.00f
            else -> 0.72f
        }
        val shastaCount = when {
            isNight || isLongExposure || isPureZero || !currentControls.autoExposure -> 0
            hdrMode == HdrMode.HDR_PLUS_ENHANCED && frameCount >= 6 -> 2
            hdrMode == HdrMode.HDR_PLUS_ENHANCED && frameCount >= 3 -> 1
            hdrMode == HdrMode.HDR_PLUS && frameCount >= 4 -> 1
            hdrMode == HdrMode.HDR && frameCount >= 3 -> 1
            else -> 0
        }
        val useShasta = shastaCount > 0
        val upscale = if (isSabreSuperRes && frameCount >= 2) 2.0f else 1.0f
        val saveDng = isPureZero ||
            currentPhotoFormat == PhotoCaptureFormat.RAW_PLUS_JPEG ||
            (isLongExposure && currentControls.mergedMultiFrameDng)
        val mergedDng = currentControls.mergedMultiFrameDng && !isPureZero && frameCount >= 2
        val useZsl = currentControls.zslPreBufferEnabled && !isLongExposure && !isNight && !isPureZero
        val shutterMonoNs = System.nanoTime()

        val tag = when {
            isPureZero -> "PureZero_1F"
            isLongExposure -> "LongExp${currentControls.longExposureDuration.label}_${frameCount}F"
            isNight -> if (tripodNow) "NightTripod_${frameCount}F" else "NightVK_${frameCount}F"
            saveDng -> "DngSabre12_${frameCount}F"
            isSabreSuperRes -> "${hdrMode.badge.replace(" ", "")}Sabre50_${frameCount}F"
            else -> "${hdrMode.badge.replace(" ", "")}Sabre12_${frameCount}F"
        }

        val blk4 = extractBlackLevel4(chars, baseRes)
        val blk = (blk4[0] + blk4[1] + blk4[2] + blk4[3]) * 0.25f
        val wht = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val awb = extractAwbGains(baseRes, currentControls)
        val ccm = extractHardwareCcmColumnMajor(baseRes)
        val lsc = extractLensShadingData(baseRes)
        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        val previewIso = baseRes?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
        val previewExpNs = baseRes?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L

        val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 6f)
        // -1.0f sentinel tells C++ Manual Exposure (ISO/Shutter) is active so auto-gain never fights manual settings!
        val evBiasMul = if (!currentControls.autoExposure) {
            -1.0f
        } else {
            2.0.pow((currentControls.evCompensation * evStep).toDouble()).toFloat().coerceIn(0.25f, 4.0f)
        }
        val isSmallOrUw = activeOpenedCameraId == "2" || lens.zoomLabel == "0.6x" || lens.isFront
        val defringeStrength = if (isSmallOrUw) 0.90f else 0.55f

        val timeoutMs = when {
            isLongExposure -> max(12000L, frameCount * 420L + 3500L)
            isNight -> max(8500L, frameCount * (if (tripodNow) 520L else 420L) + 3000L)
            else -> max(6000L, frameCount * 320L + 2500L)
        }

        val preFilledCount: Int
        synchronized(rawBurstLock) {
            if (rawBurstActive) {
                emitStatus("جاري التقاط الإطارات...", isDebugOrInfo = true)
                return
            }
            val started = NativeRawPipeline.startBurst(
                handle = ringHandle,
                targetCount = frameCount,
                usesShasta = useShasta,
                isNightMode = isNight,
                cfaPattern = cfa,
                blackLevel = blk,
                whiteLevel = wht,
                hdrPlusEnhanced = hdrPlusFlag,
                fallbackIso = previewIso.coerceAtLeast(100),
                fallbackExpNs = previewExpNs.coerceAtLeast(16_000_000L),
                useZslPreBuffer = useZsl,
                isLongExposure = isLongExposure,
                isPureZero = isPureZero,
            )
            if (!started) {
                emitStatus("جاري تحضير الحساس...", isDebugOrInfo = true)
                return
            }
            preFilledCount = NativeRawPipeline.getBurstReceivedCount(ringHandle)
            rawBurstActive = true
            nativeBurstRingHandle = ringHandle
            rawBurstSize = rawSize
            rawBurstIsNight = isNight
            rawBurstIsLongExposure = isLongExposure
            rawBurstIsPureZero = isPureZero
            rawBurstTargetCount = frameCount
            rawBurstRequestedCount = frameCount
            rawBurstUpscale = upscale
            rawBurstZoomRatio = currentControls.zoomRatio.coerceAtLeast(1.0f)
            rawBurstSaveDng = saveDng
            rawBurstMergedDng = mergedDng
            rawBurstUltraHdr = currentControls.ultraHdrEnabled && !isPureZero && !currentControls.cameraFrameEnabled
            rawBurstApplyFrame = currentControls.cameraFrameEnabled
            rawBurstFrameSignature = currentControls.cameraFrameSignature
            rawBurstMotionPhoto = currentControls.motionPhotoEnabled && motionPhotoRecorder.isRunning() && !isLongExposure
            rawBurstShutterMonoNs = shutterMonoNs
            rawBurstFaceSkinGuard = currentControls.faceAwareMetering && lastDetectedFaceCount > 0
            rawBurstHdrLtmStrength = hdrLtmStrength
            rawBurstEvBiasMul = evBiasMul
            rawBurstDefringeStrength = defringeStrength
            rawBurstTag = tag
            nativeBurstBlk4 = blk4
            nativeBurstAwb = awb
            nativeBurstCcm = ccm
            nativeBurstLsc = lsc
            pendingDngResults.clear()
            pendingBurstRefResult = null

            rawBurstTimeoutRunnable?.let { camHandler?.removeCallbacks(it) }
            val timeout = Runnable { finalizeRawBurstIfReady(force = true) }
            rawBurstTimeoutRunnable = timeout
            camHandler?.postDelayed(timeout, timeoutMs)
        }
        inFlightCapturing.set(1)
        notifyQueueStatus()

        // True Zero Shutter Lag fast-path: if rolling pre-buffer already satisfied the frame target, develop immediately!
        if (preFilledCount >= frameCount) {
            finalizeRawBurstIfReady(force = true)
            return
        }

        // Stage 1 Feedback ("ابقَ ثابتاً · Hold still") whenever collecting multi-frame RAW burst
        if (frameCount > 1) {
            onCaptureStageChanged(CaptureStage.HOLD_STILL, preFilledCount, frameCount)
        }

        val remainingFrames = (frameCount - preFilledCount).coerceAtLeast(1)

        try {
            // GCam HDR+ OIS Low-ISO Exposure Control (v14.0.1 verified baseline preserved untouched for standard Photo!)
            val useOisLowIso = currentControls.autoExposure &&
                previewIso > 135 && previewExpNs > 0L &&
                (lens.supportsOis && currentControls.oisEnabled)

            val sensorMinExp = lens.exposureRangeNs.lower
            val sensorMaxExp = lens.exposureRangeNs.upper
            val oisTargetShutterNs: Long
            val oisTargetIso: Int
            val shastaDarkShutterNs: Long
            val shastaScale = when (hdrMode) {
                HdrMode.HDR_PLUS_ENHANCED -> 0.20 // True -2.3 EV highlight recovery
                HdrMode.HDR_PLUS -> 0.28          // -1.85 EV highlight recovery
                HdrMode.HDR -> 0.34               // -1.55 EV highlight recovery
                HdrMode.OFF -> 1.0
            }
            if (isLongExposure && currentControls.autoExposure && previewExpNs > 0L && previewIso > 0) {
                val evProduct = previewIso.toDouble() * previewExpNs.toDouble()
                val desiredLongShutter = (if (tripodNow) 250_000_000L else 125_000_000L).coerceIn(sensorMinExp, sensorMaxExp)
                val minIso = lens.isoRange.lower.coerceAtLeast(50)
                val maxIso = lens.isoRange.upper
                oisTargetShutterNs = (evProduct / minIso.toDouble()).toLong().coerceIn(sensorMinExp, desiredLongShutter)
                oisTargetIso = (evProduct / oisTargetShutterNs.toDouble()).toInt().coerceIn(minIso, maxIso)
                shastaDarkShutterNs = oisTargetShutterNs
            } else if (useOisLowIso) {
                val evProduct = previewIso.toDouble() * previewExpNs.toDouble()
                val isDimRoom = previewIso >= 350
                val targetEv = evProduct * when {
                    isNight && tripodNow -> 1.05
                    isNight -> 0.90
                    isDimRoom -> 0.56
                    else -> 0.65
                }
                val maxHandheldShutter = when {
                    isNight && tripodNow -> 250_000_000L // 1/4s braced/tripod ultra-clean night RAW
                    isNight -> 100_000_000L              // 1/10s handheld OIS Night Mode RAW
                    isDimRoom -> 41_666_666L             // 1/24s OIS indoor ceiling (v14.0.1 verified)
                    else -> 25_000_000L                  // 1/40s daylight tack-sharp (v14.0.1 verified)
                }
                val minIso = lens.isoRange.lower.coerceAtLeast(50)
                val maxIso = lens.isoRange.upper
                val idealShutterForMinIso = (targetEv / minIso.toDouble()).toLong()
                val maxAllowedShutter = maxHandheldShutter.coerceIn(sensorMinExp, sensorMaxExp)
                val minAllowedShutter = sensorMinExp.coerceAtMost(maxAllowedShutter)
                oisTargetShutterNs = idealShutterForMinIso.coerceIn(minAllowedShutter, maxAllowedShutter)
                oisTargetIso = (targetEv / oisTargetShutterNs.toDouble()).toInt().coerceIn(minIso, maxIso)
                shastaDarkShutterNs = (oisTargetShutterNs * shastaScale).toLong().coerceAtLeast(sensorMinExp)
            } else {
                oisTargetShutterNs = previewExpNs.coerceIn(sensorMinExp, sensorMaxExp)
                oisTargetIso = previewIso.coerceIn(lens.isoRange.lower, lens.isoRange.upper)
                shastaDarkShutterNs = (oisTargetShutterNs * shastaScale).toLong().coerceAtLeast(sensorMinExp)
            }

            val canManualShasta = previewIso > 0 && previewExpNs > 0L
            val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val darkOffsetSteps = ((if (hdrPlusFlag) -1.85f else -1.5f) / evStep.coerceAtLeast(0.1f)).toInt()
            val darkEv = if (evRange != null) {
                (currentControls.evCompensation + darkOffsetSteps).coerceIn(evRange.lower, evRange.upper)
            } else currentControls.evCompensation

            val effectiveShasta = shastaCount.coerceAtMost((remainingFrames - 1).coerceAtLeast(0))
            val burst = List(remainingFrames) { idx ->
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    applyControlsToBuilder(this, forVideo = false, forStillCapture = true)
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                    set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                    val isDarkShasta = effectiveShasta > 0 && idx >= remainingFrames - effectiveShasta
                    if (isDarkShasta) setTag("SHASTA_DARK")
                    if (useOisLowIso || isLongExposure) {
                        set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_SENSITIVITY, oisTargetIso)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, if (isDarkShasta) shastaDarkShutterNs else oisTargetShutterNs)
                    } else if (isDarkShasta && canManualShasta) {
                        // True single-frame -2 EV highlight recovery bracket on ALL lenses (even non-OIS UW/Front!)
                        set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_SENSITIVITY, oisTargetIso)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, shastaDarkShutterNs)
                    } else if (isDarkShasta) {
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, darkEv)
                    }
                    addTarget(rawSurface)
                }.build()
            }

            val isoInfo = if (useOisLowIso || isLongExposure) " · ISO $oisTargetIso @ ${FormatUtils.formatShutter(oisTargetShutterNs)}" else ""
            val zslInfo = if (preFilledCount > 0) " (ZSL+${preFilledCount}F)" else ""
            val gradeNow = glEngine.currentGradeParams()
            val lutTag = if (gradeNow.preset.assetLutPath != null || (gradeNow.activeLutName != null && !gradeNow.displayLutOnly)) " +3DLUT" else ""
            val thTag = throttleNote?.let { " [$it]" } ?: ""
            val msg = when {
                isPureZero -> "VK1.3 Pure Zero (1F DNG)$isoInfo"
                isLongExposure -> "VK1.3 تعريض طويل ${currentControls.longExposureDuration.label} (${frameCount}F)$isoInfo"
                isNight -> "VK1.3 ليلي${if (tripodNow) " Tripod" else ""} (${frameCount}F)$lutTag$isoInfo$thTag"
                saveDng -> "VK1.3 ${if (mergedDng) "Merged " else ""}DNG+JPG (${frameCount}F)$zslInfo$lutTag$isoInfo$thTag"
                isSabreSuperRes -> "VK1.3 ${hdrMode.badge} 50MP (${frameCount}F)$zslInfo$lutTag$isoInfo$thTag"
                else -> "VK1.3 ${hdrMode.badge} 12MP (${frameCount}F)$zslInfo$lutTag$isoInfo$thTag"
            }
            emitStatus(msg, isDebugOrInfo = true)

            session.captureBurst(
                burst,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: previewIso.coerceAtLeast(100)
                        val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: previewExpNs.coerceAtLeast(16_000_000L)
                        val isDark = r.tag == "SHASTA_DARK"
                        synchronized(rawBurstLock) {
                            if (rawBurstActive) {
                                if (!isDark && pendingBurstRefResult == null) {
                                    pendingBurstRefResult = result
                                }
                                if (saveDng) pendingDngResults[ts] = result
                            }
                        }
                        NativeRawPipeline.attachCaptureResult(ringHandle, ts, iso, expNs, isDark)
                        if (NativeRawPipeline.getBurstReceivedCount(ringHandle) >= frameCount) {
                            finalizeRawBurstIfReady(force = false)
                        }
                    }
                },
                camHandler
            )
        } catch (e: Throwable) {
            val cancelHandle: Long
            synchronized(rawBurstLock) {
                rawBurstActive = false
                cancelHandle = nativeBurstRingHandle
                nativeBurstRingHandle = 0L
                rawBurstTimeoutRunnable?.let { camHandler?.removeCallbacks(it) }
                rawBurstTimeoutRunnable = null
                pendingDngResults.clear()
                pendingBurstRefResult = null
            }
            if (cancelHandle != 0L) NativeRawPipeline.cancelBurst(cancelHandle)
            inFlightCapturing.set(0)
            notifyQueueStatus()
            emitStatus("تعذر الالتقاط: ${e.message}")
        }
    }

    private fun finalizeRawBurstIfReady(force: Boolean) {
        val ringHandle: Long
        val burstId: Long
        var blk4: FloatArray
        var awb: FloatArray
        var ccm: FloatArray
        var lsc: RawBurstMerger.LensShadingData
        val burstRefRes: TotalCaptureResult?
        val rawSize: Size
        val isNight: Boolean
        val isLongExposure: Boolean
        val isPureZero: Boolean
        val saveDng: Boolean
        val mergedDng: Boolean
        val ultraHdr: Boolean
        val applyFrame: Boolean
        val frameSignature: String
        val doMotionPhoto: Boolean
        val shutterMonoNs: Long
        val faceSkinGuard: Boolean
        val hdrLtmStrength: Float
        val evBiasMul: Float
        val defringeStrength: Float
        val requestedCount: Int
        val upscale: Float
        val capturedZoom: Float
        val tag: String
        val totalCount: Int
        val dngResultsSnapshot: Map<Long, TotalCaptureResult>
        val lens = currentLens
        val chars = characteristics

        synchronized(rawBurstLock) {
            if (!rawBurstActive) return
            ringHandle = nativeBurstRingHandle
            val count = if (ringHandle != 0L) NativeRawPipeline.getBurstReceivedCount(ringHandle) else 0
            if (ringHandle == 0L || (!force && count < rawBurstTargetCount)) return

            // <0.05ms lock-free handoff: detaches pinned RAW slots into an independent burst ticket,
            // immediately releasing the ring so Burst #2 can capture while Burst #1 develops on Vulkan Queue #1!
            burstId = if (count > 0) NativeRawPipeline.detachBurst(ringHandle) else 0L

            rawBurstActive = false
            nativeBurstRingHandle = 0L
            rawBurstTimeoutRunnable?.let { camHandler?.removeCallbacks(it) }
            rawBurstTimeoutRunnable = null
            dngResultsSnapshot = if (rawBurstSaveDng) HashMap(pendingDngResults) else emptyMap()
            pendingDngResults.clear()
            burstRefRes = pendingBurstRefResult
            pendingBurstRefResult = null
            rawSize = rawBurstSize
            isNight = rawBurstIsNight
            isLongExposure = rawBurstIsLongExposure
            isPureZero = rawBurstIsPureZero
            saveDng = rawBurstSaveDng
            mergedDng = rawBurstMergedDng
            ultraHdr = rawBurstUltraHdr
            applyFrame = rawBurstApplyFrame
            frameSignature = rawBurstFrameSignature
            doMotionPhoto = rawBurstMotionPhoto
            shutterMonoNs = rawBurstShutterMonoNs
            faceSkinGuard = rawBurstFaceSkinGuard
            hdrLtmStrength = rawBurstHdrLtmStrength
            evBiasMul = rawBurstEvBiasMul
            defringeStrength = rawBurstDefringeStrength
            requestedCount = rawBurstRequestedCount.coerceAtLeast(count)
            upscale = rawBurstUpscale
            capturedZoom = rawBurstZoomRatio
            tag = rawBurstTag
            blk4 = nativeBurstBlk4
            awb = nativeBurstAwb
            ccm = nativeBurstCcm
            lsc = nativeBurstLsc
            totalCount = count
        }

        inFlightCapturing.set(0)

        if (totalCount <= 0 || burstId == 0L || chars == null || lens == null) {
            if (burstId != 0L) NativeRawPipeline.discardDetachedBurst(ringHandle, burstId)
            else if (ringHandle != 0L) NativeRawPipeline.cancelBurst(ringHandle)
            notifyQueueStatus()
            emitStatus("تعذر استلام إطارات RAW من الحساس")
            return
        }

        // Refresh per-sensor black level, AWB, CCM & LSC directly from the actual captured Reference frame
        // (eliminates stale/unconverged pink tint on the very first shot after switching to 0.6x UW!)
        if (burstRefRes != null) {
            blk4 = extractBlackLevel4(chars, burstRefRes)
            awb = extractAwbGains(burstRefRes, currentControls)
            ccm = extractHardwareCcmColumnMajor(burstRefRes)
            val freshLsc = extractLensShadingData(burstRefRes)
            if (freshLsc.cols > 1 && freshLsc.rows > 1) {
                lsc = freshLsc
            }
        }

        // Stage 2 Handoff: RAW capture is COMPLETE — immediately vibrate light tick & switch pill to "Processing…"
        // so the user knows it is 100% safe to move the phone or fire the next shot!
        if (totalCount > 1) {
            onBurstCollectedHaptic()
        }
        onCaptureStageChanged(CaptureStage.PROCESSING, totalCount, requestedCount)

        val rot = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val aperture = lens.aperture
        val focal = lens.focalLengthMm
        val base35mm = when {
            lens.zoomLabel == "0.6x" -> 15f
            lens.isFront -> 22f
            else -> 24f
        }
        val focal35mm = (base35mm * capturedZoom).roundToInt().coerceAtLeast(13)
        val isFront = lens.isFront
        val isPortraitMode = currentMode == CameraMode.PORTRAIT
        val photoRawGain = extractPostRawGain(burstRefRes ?: latestRepeatingResult)

        inFlightDeveloping.incrementAndGet()
        notifyQueueStatus()

        computeExecutor.execute {
            var createdUri: Uri? = null
            var burstConsumed = false
            try {
                if (!stillPipeline.isAvailable) {
                    emitStatus("محرك Vulkan 1.3 Compute غير جاهز")
                    return@execute
                }

                val grade = glEngine.currentGradeParams()
                val applyCustomLut = grade.activeLutName != null && !grade.displayLutOnly && grade.lutIntensity > 0.005f
                val applyPresetLut = grade.preset.assetLutPath != null && grade.presetIntensity > 0.005f
                val dngDirectBuf = if (saveDng) {
                    ByteBuffer.allocateDirect(rawSize.width * rawSize.height * 2).order(ByteOrder.LITTLE_ENDIAN)
                } else null

                val nowDate = Date()
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(nowDate)
                val exifDate = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(nowDate)
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "LP_${tag}_$ts.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/LumaPro")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                createdUri = uri
                if (uri == null) {
                    emitStatus("تعذر إنشاء ملف الصورة في المعرض")
                    return@execute
                }
                val pfd = context.contentResolver.openFileDescriptor(uri, "w")
                if (pfd == null) {
                    try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
                    emitStatus("تعذر فتح ملف الصورة للكتابة")
                    return@execute
                }

                val gradeFloats = floatArrayOf(
                    grade.presetIntensity,
                    grade.denoise,
                    grade.sharpness,
                    grade.tone,
                    grade.warmth,
                    grade.contrast,
                    grade.saturation,
                    grade.vibrance,
                    grade.shadows,
                    grade.highlights,
                    grade.grain,
                    grade.vignette,
                    ((System.nanoTime() % 1_000_000L) / 1000.0f),
                    grade.styleTone,
                    grade.styleColor,
                    grade.halation,
                    grade.preset.opticalSharpnessScale,
                    if (isPortraitMode) grade.skinSmoothFallback else 0f,
                    hdrLtmStrength,
                    evBiasMul,
                    defringeStrength,
                )

                val exifExtras = buildString {
                    if (isNight) append("+Night")
                    if (isLongExposure) append("+LongExp")
                    if (isPureZero) append("+PureZero")
                    if (applyPresetLut) append("+${grade.preset.shortName}")
                    if (applyCustomLut) append("+3DLUT")
                    if (ultraHdr) append("+UltraHDR")
                }

                burstConsumed = true
                val r = pfd.use {
                    stillPipeline.developDetachedBurstToJpegFd(
                        ringHandle = ringHandle,
                        burstId = burstId,
                        blackLevel4 = blk4,
                        awbGains = awb,
                        ccmColMajor = ccm,
                        lsc = lsc,
                        photoRawGain = photoRawGain,
                        sensorRotation = rot,
                        mirrorX = isFront,
                        zoomRatio = capturedZoom,
                        upscaleFactor = upscale,
                        presetId = grade.preset.shaderId,
                        skinGuard = grade.skinToneGuard || faceSkinGuard,
                        applyCustomLut = applyCustomLut,
                        applyPresetLut = applyPresetLut,
                        lutIntensity = grade.lutIntensity,
                        gradeFloats = gradeFloats,
                        outDngDirectBuf = dngDirectBuf,
                        mergedMultiFrameDng = mergedDng,
                        ultraHdrEnabled = ultraHdr,
                        aperture = aperture,
                        focalLengthMm = focal,
                        exifSoftware = "LumaPro v15.0.0-beta1.3 (Vulkan1.3-Q1-AHB$exifExtras)",
                        exifDateTime = exifDate,
                        outFd = it.fd,
                    )
                }

                if (r != null && r.ok) {
                    val thumb = r.thumbRgba160?.takeIf { it.size == 160 * 160 * 4 }?.let { bytes ->
                        try {
                            Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888).apply {
                                copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
                            }
                        } catch (_: Throwable) {
                            null
                        }
                    }

                    var dngSavedOk = false
                    if (saveDng && dngDirectBuf != null && r.dngRaw16Written) {
                        val refRes = dngResultsSnapshot[r.refTimestampNs]
                            ?: dngResultsSnapshot.values.firstOrNull()
                            ?: burstRefRes
                            ?: latestRepeatingResult
                        if (refRes != null) {
                            dngSavedOk = saveRawDngFromBuffer(
                                rawSize = rawSize,
                                rawDirectBuf = dngDirectBuf,
                                chars = chars,
                                result = refRes,
                                sensorRotation = rot,
                                mirrorX = isFront,
                                thumb = thumb,
                                ts = ts,
                            )
                        }
                    }

                    // Optional Leica/Hasselblad Metadata Camera Frame (OFF by default)
                    if (applyFrame) {
                        val isLeica = grade.preset == ColorPreset.LEICA_LOOK ||
                            grade.preset == ColorPreset.LEICA_VIBRANT ||
                            grade.preset == ColorPreset.LEICA_BW_NATURAL ||
                            grade.preset == ColorPreset.LEICA_BW_HC
                        val isMono = grade.preset == ColorPreset.LEICA_BW_NATURAL ||
                            grade.preset == ColorPreset.LEICA_BW_HC ||
                            grade.preset == ColorPreset.IPHONE_DRAMATIC_BW ||
                            grade.styleColor <= -0.95f
                        CameraFrameRenderer.applyMetadataFrame(
                            context = context,
                            jpegUri = uri,
                            meta = CameraFrameRenderer.FrameMeta(
                                focalLength35mm = focal35mm,
                                aperture = aperture,
                                shutterText = FormatUtils.formatShutter(r.refExposureNs),
                                iso = r.refIso,
                                presetName = grade.preset.shortName,
                                isLeicaStyle = isLeica,
                                isMonochromeStyle = isMono,
                                signature = frameSignature,
                            )
                        )
                    }

                    // Optional Android Motion Photo V2 MP4 clip embed
                    var motionPhotoEmbedded = false
                    if (doMotionPhoto) {
                        motionPhotoEmbedded = motionPhotoRecorder.captureClipAndAppendToJpeg(
                            context = context,
                            jpegUri = uri,
                            shutterMonoNs = shutterMonoNs,
                        )
                    }

                    // Note: inline APP1 Exif was already streamed natively before Ultra HDR Gainmap -> DO NOT call writeRealExif!
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try {
                            val doneVals = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                            context.contentResolver.update(uri, doneVals, null, null)
                        } catch (_: Throwable) {}
                    }

                    val mp = (r.outWidth.toDouble() * r.outHeight.toDouble()) / 1_000_000.0
                    val modeNote = buildString {
                        if (isPureZero) append(" · PureZero")
                        if (isLongExposure) append(" · LongExp")
                        if (isNight) append(" · Night")
                        if (r.hadHighlightBracket) append(" + HDR+")
                        if (r.wroteUltraHdr) append(" + UltraHDR")
                        if (r.usedCustomLut || applyPresetLut) append(" + 3DLUT")
                        if (dngSavedOk) append(if (r.mergedDngWritten) " + MergedDNG" else " + DNG")
                        if (motionPhotoEmbedded) append(" + Live")
                    }
                    val ahbNote = if (r.zeroCopyAhbFrames > 0) {
                        "VK-Q1 ${r.keptFrames}/${requestedCount}F"
                    } else {
                        "VK-Stage ${r.keptFrames}/${requestedCount}F"
                    }
                    onMediaSaved(uri, thumb)
                    emitStatus(
                        "${"%.1f".format(mp)}MP · $ahbNote · " +
                            "${"%.0f".format(r.alignDurationMs)}+${"%.0f".format(r.vkDurationMs)}+${"%.0f".format(r.jpegDurationMs)}ms$modeNote ✓",
                        isDebugOrInfo = true,
                    )
                } else {
                    try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
                    val errDetail = r?.errorMsg?.takeIf { it.isNotBlank() } ?: stillPipeline.lastError ?: "unknown"
                    emitStatus("تعذر التطوير عبر Vulkan 1.3 ($errDetail)")
                }
            } catch (e: Throwable) {
                createdUri?.let { u -> try { context.contentResolver.delete(u, null, null) } catch (_: Throwable) {} }
                emitStatus("خطأ في معالجة Vulkan 1.3: ${e.message}")
            } finally {
                if (!burstConsumed) {
                    NativeRawPipeline.discardDetachedBurst(ringHandle, burstId)
                }
                inFlightDeveloping.decrementAndGet()
                notifyQueueStatus()
            }
        }
    }

    private fun handleIncomingJpeg(jpegBytes: ByteArray, expectedSize: Size, is50Mp: Boolean) {
        val stackingActive: Boolean
        synchronized(mfnrLock) { stackingActive = mfnrTargetCount > 0 }

        if (stackingActive) {
            val rawBmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return
            val upright = applyExifOrientation(rawBmp, jpegBytes)
            if (upright !== rawBmp) rawBmp.recycle()

            val readyBatch: List<Bitmap>?
            synchronized(mfnrLock) {
                mfnrFrames.add(upright)
                if (mfnrFrames.size >= mfnrTargetCount) {
                    readyBatch = ArrayList(mfnrFrames)
                    mfnrFrames.clear()
                    mfnrTargetCount = 0
                } else {
                    readyBatch = null
                }
            }
            if (readyBatch != null) {
                computeExecutor.execute {
                    try {
                        val stacked = MfnrStacker.stackFrames(readyBatch)
                        readyBatch.forEach { it.recycle() }
                        saveGradedBitmap(stacked, "MFNR")
                    } catch (e: Exception) {
                        emitStatus("تعذر دمج الإطارات: ${e.message}")
                    }
                }
            }
            return
        }

        // Phase 5C alpha3.1: Honest binary inspection of Camera2 Extension JPEG output (BOKEH depth XMP/MPF & HDR Gainmap)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && extensionSession != null) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
            val realW = opts.outWidth.takeIf { it > 0 } ?: expectedSize.width
            val realH = opts.outHeight.takeIf { it > 0 } ?: expectedSize.height
            val camIdStr = activeOpenedCameraId ?: currentLens?.cameraId ?: "?"
            when (activeExtensionMode) {
                CameraExtensionCharacteristics.EXTENSION_BOKEH -> {
                    val hasDepthXmp = containsAsciiMarker(jpegBytes, "GDepth") ||
                        containsAsciiMarker(jpegBytes, "DepthMap") ||
                        containsAsciiMarker(jpegBytes, "Container:Directory")
                    val hasMpf = containsAsciiMarker(jpegBytes, "MPF\u0000")
                    val hasMiDepth = containsAsciiMarker(jpegBytes, "depthmap") ||
                        containsAsciiMarker(jpegBytes, "MiCamera")
                    val depthSummary = buildString {
                        append("ID=$camIdStr BOKEH (id=2) ${realW}×${realH}")
                        append(" · DynamicDepthXMP=${if (hasDepthXmp) "YES" else "NO"}")
                        append(" · MPF=${if (hasMpf) "YES" else "NO"}")
                        if (hasMiDepth) append(" · XiaomiXMP=YES")
                    }
                    RodinNativeFeatureRegistry.update(
                        RodinFeatureId.BOKEH_EXT,
                        NativeFeatureVerdict.WORKING_ACTIVE,
                        depthSummary
                    )
                    onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
                }
                CameraExtensionCharacteristics.EXTENSION_HDR -> {
                    val hasGainmap = containsAsciiMarker(jpegBytes, "hdrgm:Version") ||
                        containsAsciiMarker(jpegBytes, "GainMap")
                    RodinNativeFeatureRegistry.update(
                        RodinFeatureId.HDR_EXT,
                        NativeFeatureVerdict.WORKING_ACTIVE,
                        "ID=$camIdStr HDR (id=3) ${realW}×${realH} · GainmapXMP=${if (hasGainmap) "YES" else "NO"}"
                    )
                    onNativeFeaturesUpdated(RodinNativeFeatureRegistry.snapshotList())
                }
            }
        }

        val pureNeutral = glEngine.currentGradeParams().isPureNeutral()
        if (pureNeutral) {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val tag = if (is50Mp) "50MP" else "LUMA"
            val uri = insertImageMediaStore("LP_${tag}_$ts.jpg") ?: return
            context.contentResolver.openOutputStream(uri)?.use { it.write(jpegBytes) }

            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
            val realW = opts.outWidth.takeIf { it > 0 } ?: expectedSize.width
            val realH = opts.outHeight.takeIf { it > 0 } ?: expectedSize.height
            val mp = (realW.toDouble() * realH.toDouble()) / 1_000_000.0

            val thumb = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, BitmapFactory.Options().apply { inSampleSize = 16 })
            onMediaSaved(uri, thumb)
            emitStatus("${realW}×${realH} (${"%.1f".format(mp)} MP) ✓", isDebugOrInfo = true)
            return
        }

        val rawBmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return
        val uprightBmp = applyExifOrientation(rawBmp, jpegBytes)
        if (uprightBmp !== rawBmp) rawBmp.recycle()
        saveGradedBitmap(uprightBmp, if (is50Mp) "50MP" else "LUMA")
    }

    private fun saveGradedBitmap(uprightBmp: Bitmap, tag: String) {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val mp = (uprightBmp.width.toDouble() * uprightBmp.height.toDouble()) / 1_000_000.0
        glEngine.gradeBitmapOnGpu(uprightBmp) { gradedBmp ->
            try {
                val outStream = ByteArrayOutputStream()
                gradedBmp.compress(Bitmap.CompressFormat.JPEG, 99, outStream)
                val uri = insertImageMediaStore("LP_${tag}_$ts.jpg")
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(outStream.toByteArray()) }
                    val thumb = Bitmap.createScaledBitmap(gradedBmp, 160, 160, true)
                    onMediaSaved(uri, thumb)
                    val suffix = if (tag == "MFNR") " (4F)" else ""
                    emitStatus("${gradedBmp.width}×${gradedBmp.height} (${"%.1f".format(mp)} MP)$suffix ✓", isDebugOrInfo = true)
                }
            } finally {
                if (gradedBmp !== uprightBmp) gradedBmp.recycle()
                uprightBmp.recycle()
            }
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, jpegBytes: ByteArray): Bitmap {
        val orientation = try {
            ExifInterface(ByteArrayInputStream(jpegBytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Throwable) { ExifInterface.ORIENTATION_NORMAL }
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
    }

    private fun insertImageMediaStore(displayName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/LumaPro")
            }
        }
        return context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }

    private fun exifOrientationForDng(sensorRotation: Int, mirrorX: Boolean): Int {
        return when ((sensorRotation % 360 + 360) % 360) {
            90 -> if (mirrorX) ExifInterface.ORIENTATION_TRANSPOSE else ExifInterface.ORIENTATION_ROTATE_90
            180 -> if (mirrorX) ExifInterface.ORIENTATION_FLIP_VERTICAL else ExifInterface.ORIENTATION_ROTATE_180
            270 -> if (mirrorX) ExifInterface.ORIENTATION_TRANSVERSE else ExifInterface.ORIENTATION_ROTATE_270
            else -> if (mirrorX) ExifInterface.ORIENTATION_FLIP_HORIZONTAL else ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun saveRawDngFromBuffer(
        rawSize: Size,
        rawDirectBuf: ByteBuffer,
        chars: CameraCharacteristics,
        result: TotalCaptureResult,
        sensorRotation: Int,
        mirrorX: Boolean,
        thumb: Bitmap?,
        ts: String,
    ): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "LP_RAW_$ts.dng")
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/LumaPro")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            rawDirectBuf.position(0)
            rawDirectBuf.order(ByteOrder.LITTLE_ENDIAN)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                DngCreator(chars, result).use { creator ->
                    creator.setOrientation(exifOrientationForDng(sensorRotation, mirrorX))
                    if (thumb != null && !thumb.isRecycled) {
                        try { creator.setThumbnail(thumb) } catch (_: Throwable) {}
                    }
                    creator.writeByteBuffer(out, rawSize, rawDirectBuf, 0L)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    context.contentResolver.update(uri, done, null, null)
                } catch (_: Throwable) {}
            }
            true
        } catch (_: Throwable) {
            try { context.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
            false
        }
    }

    // --- Video Recording (RAW DirectLog MotionCam / GPU Live-Lens-Switch / Direct Native 4K60) ---
    fun toggleRecording() {
        if (isRecording) stopRecordingIfNeeded()
        else if (currentVideoPipeline == VideoPipelineMode.DIRECT_4K_NATIVE) startDirectHardware4kRecording()
        else startGpuOrRawDirectLogRecording()
    }

    private fun startDirectHardware4kRecording() {
        val device = cameraDevice ?: return
        val previewSurface = glInputSurface ?: return
        val lens = currentLens ?: return
        if (isRecording) return

        try {
            val videoSize = pickBestDirectHardwareVideoSize()
            val use10BitHlg = currentControls.hdr10BitDirect &&
                lens.supports10BitHlg && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val name = "LP_4K_${videoSize.width}x${videoSize.height}_${currentVideoFps.fps}fps_$ts.mp4"
            val (uri, pfd) = openVideoMediaStore(name)
            pendingRecordingUri = uri
            recordingPfd = pfd

            val recorder = buildConfiguredRecorder(pfd, videoSize, characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, currentVideoFps.fps)
            mediaRecorder = recorder
            activeRecordingIsDirect = true

            val previewConfig = OutputConfiguration(previewSurface)
            val recordConfig = OutputConfiguration(recorder.surface)
            if (use10BitHlg && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                recordConfig.dynamicRangeProfile = DynamicRangeProfiles.HLG10
            }

            closeSession()
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(previewConfig, recordConfig),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        isRecording = true
                        onRecordingChanged(true)
                        applyRepeatingRequest()
                        try {
                            recorder.start()
                        } catch (e: Exception) {
                            emitStatus("فشل بدء التسجيل: ${e.message}")
                            stopRecordingIfNeeded()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        emitStatus("تعذر التهيئة — جرب وضع RAW DirectLog أو GPU / LOG")
                        stopRecordingIfNeeded()
                    }
                }
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val sessReq = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    sessReq.set(
                        CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                        resolveBestVideoFpsRange(currentVideoFps.fps, isLiveRaw = false)
                    )
                    sessKeyMap[K_MTK_HFPS]?.let { key ->
                        setVendorIntArrayFlag(sessReq, key, if (currentVideoFps.fps >= 60) 1 else 0)
                    }
                    if (currentControls.videoAinrEnabled) {
                        setVendorIntArrayFlag(sessReq, sessKeyMap[K_MTK_VIDEO_AINR], 1)
                    }
                    sessKeyMap[K_HIST_ENABLE]?.let { key ->
                        setVendorByteArrayFlag(sessReq, key, 1.toByte())
                    }
                    sessionConfig.sessionParameters = sessReq.build()
                } catch (_: Throwable) {}
            }
            device.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            emitStatus("خطأ: ${e.message}")
            stopRecordingIfNeeded()
        }
    }

    private fun startGpuOrRawDirectLogRecording() {
        if (isRecording || cameraDevice == null) return
        try {
            val videoSize = FormatUtils.computeVideoDimensions(currentVideoQuality, currentAspectRatio)
            val fps = if (activeSessionUsesLiveRaw) currentVideoFps.fps.coerceAtMost(30) else currentVideoFps.fps
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val prefix = if (activeSessionUsesLiveRaw) "LP_RAWLOG" else "LP_GPU"
            val name = "${prefix}_${videoSize.width}x${videoSize.height}_${fps}fps_$ts.mp4"
            val (uri, pfd) = openVideoMediaStore(name)
            pendingRecordingUri = uri
            recordingPfd = pfd

            val recorder = buildConfiguredRecorder(pfd, videoSize, 0, fps)
            mediaRecorder = recorder
            activeRecordingIsDirect = false

            recorder.start()
            glEngine.attachRecordingSurface(recorder.surface, videoSize.width, videoSize.height)
            isRecording = true
            onRecordingChanged(true)
        } catch (e: Exception) {
            emitStatus("فشل بدء التسجيل: ${e.message}")
            stopRecordingIfNeeded()
        }
    }

    private fun openVideoMediaStore(displayName: String): Pair<Uri, ParcelFileDescriptor> {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/LumaPro")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("تعذر إنشاء ملف الفيديو")
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("تعذر فتح ملف الفيديو")
        return uri to pfd
    }

    private fun buildConfiguredRecorder(
        pfd: ParcelFileDescriptor,
        videoSize: Size,
        orientationHint: Int,
        fps: Int,
    ): MediaRecorder {
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context)
        else @Suppress("DEPRECATION") MediaRecorder()

        val audioSource = if (currentControls.proUnprocessedMic) MediaRecorder.AudioSource.UNPROCESSED
        else MediaRecorder.AudioSource.CAMCORDER

        recorder.apply {
            setAudioSource(audioSource)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(pfd.fileDescriptor)
            setVideoSize(videoSize.width, videoSize.height)
            setVideoFrameRate(fps)
            setVideoEncodingBitRate(currentVideoBitrate.mbps * 1_000_000)
            setVideoEncoder(
                if (currentEncoder == VideoEncoderType.H264_AVC) MediaRecorder.VideoEncoder.H264
                else MediaRecorder.VideoEncoder.HEVC
            )
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioEncodingBitRate(320_000)
            setAudioSamplingRate(48_000)
            setAudioChannels(2)
            if (orientationHint != 0) setOrientationHint(orientationHint)
            prepare()
        }
        return recorder
    }

    fun stopRecordingIfNeeded() {
        if (!isRecording && mediaRecorder == null) return
        val wasRecording = isRecording
        val wasDirect = activeRecordingIsDirect
        isRecording = false
        activeRecordingIsDirect = false
        onRecordingChanged(false)
        glEngine.detachRecordingSurface()
        try { mediaRecorder?.stop() } catch (_: Throwable) {}
        try { mediaRecorder?.reset(); mediaRecorder?.release() } catch (_: Throwable) {}
        mediaRecorder = null
        try { recordingPfd?.close() } catch (_: Throwable) {}
        recordingPfd = null

        val savedUri = pendingRecordingUri
        pendingRecordingUri = null
        if (wasRecording && savedUri != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val doneValues = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    context.contentResolver.update(savedUri, doneValues, null, null)
                } catch (_: Throwable) {}
            }
            onMediaSaved(savedUri, null)
            emitStatus("تم حفظ الفيديو في DCIM/LumaPro ✓", isDebugOrInfo = true)
            if (wasDirect && cameraDevice != null) createPreviewSession()
        } else if (savedUri != null) {
            try { context.contentResolver.delete(savedUri, null, null) } catch (_: Throwable) {}
        }
    }

    fun currentLiveCctKelvin(): Int = lastAutoCctKelvin.coerceIn(2200, 9000)

    fun releaseAll() {
        stopQuickBurst()
        motionPhotoRecorder.stop(glEngine)
        stopRecordingIfNeeded()
        closeSession()
        try { cameraDevice?.close() } catch (_: Throwable) {}
        cameraDevice = null
        try { glInputSurface?.release() } catch (_: Throwable) {}
        glInputSurface = null
        camThread?.quitSafely()
        camThread = null
        camHandler = null
    }

    private fun fallbackSensorAwbGains(): RggbChannelVector {
        return RggbChannelVector(
            XydriCamXProfile.FALLBACK_AWB_R,
            1.0f,
            1.0f,
            XydriCamXProfile.FALLBACK_AWB_B,
        )
    }

    private fun buildFallbackColorSpaceTransform(): ColorSpaceTransform {
        val m = XydriCamXProfile.CCM_ROW_MAJOR
        val elements = Array(9) { i -> Rational((m[i] * 10000f).roundToInt(), 10000) }
        return ColorSpaceTransform(elements)
    }

    private fun planckianRelativeRb(kelvin: Int): Pair<Float, Float> {
        val temp = kelvin.coerceIn(2200, 9000) / 100.0
        val rEmit: Double
        val gEmit: Double
        val bEmit: Double
        if (temp <= 66.0) {
            rEmit = 255.0
            gEmit = (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(10.0, 255.0)
            bEmit = if (temp <= 19.0) 10.0 else (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(10.0, 255.0)
        } else {
            rEmit = (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(10.0, 255.0)
            gEmit = (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(10.0, 255.0)
            bEmit = 255.0
        }
        // Camera WB gains neutralize emission: higher K -> higher R gain & lower B gain (warmer output)
        return (gEmit / rEmit).toFloat() to (gEmit / bEmit).toFloat()
    }

    private fun computeManualRggb(kelvin: Int, tint: Float = 0f): RggbChannelVector {
        val anchor = wbManualAnchorGains ?: lastAutoAwbGains ?: fallbackSensorAwbGains()
        val anchorK = wbManualAnchorKelvin.coerceIn(2200, 9000)
        val (rNow, bNow) = planckianRelativeRb(kelvin)
        val (rBase, bBase) = planckianRelativeRb(anchorK)
        val relR = (rNow / rBase.coerceAtLeast(0.05f)).coerceIn(0.45f, 2.2f)
        val relB = (bNow / bBase.coerceAtLeast(0.05f)).coerceIn(0.45f, 2.2f)
        // Green (-1) .. Neutral (0) .. Magenta (+1) tint adjustment keeping G=1.0 so luma stays rock steady
        val tintMul = (1.0f + tint.coerceIn(-1f, 1f) * 0.16f).coerceIn(0.78f, 1.24f)
        val gBase = ((anchor.greenEven + anchor.greenOdd) * 0.5f).coerceAtLeast(0.1f)
        val outR = ((anchor.red / gBase) * relR * tintMul).coerceIn(0.65f, 4.5f)
        val outB = ((anchor.blue / gBase) * relB * tintMul).coerceIn(0.65f, 4.5f)
        return RggbChannelVector(outR, 1.0f, 1.0f, outB)
    }

    private fun containsAsciiMarker(bytes: ByteArray, needle: String): Boolean {
        val nLen = needle.length
        if (nLen == 0 || bytes.size < nLen) return false
        val first = needle[0].code.toByte()
        val limit = bytes.size - nLen
        var i = 0
        while (i <= limit) {
            if (bytes[i] == first) {
                var matched = true
                for (j in 1 until nLen) {
                    if (bytes[i + j] != needle[j].code.toByte()) {
                        matched = false
                        break
                    }
                }
                if (matched) return true
            }
            i++
        }
        return false
    }
}
