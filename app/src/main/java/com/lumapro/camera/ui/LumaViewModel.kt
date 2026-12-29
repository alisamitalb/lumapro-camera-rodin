package com.lumapro.camera.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lumapro.camera.camera.AudioLevelMonitor
import com.lumapro.camera.camera.HorizonLevelSensor
import com.lumapro.camera.camera.LumaCameraController
import com.lumapro.camera.camera.LumaSoundEngine
import com.lumapro.camera.camera.NativeRawPipeline
import com.lumapro.camera.camera.RodinRootHalBridge
import com.lumapro.camera.camera.RootHalStatus
import com.lumapro.camera.camera.SensorInspector
import com.lumapro.camera.gl.CinemaGlEngine
import com.lumapro.camera.gl.CubeLutParser
import com.lumapro.camera.model.AspectRatioMode
import com.lumapro.camera.model.CameraMode
import com.lumapro.camera.model.ColorGradeParams
import com.lumapro.camera.model.ColorPreset
import com.lumapro.camera.model.LensInfo
import com.lumapro.camera.model.LiveTelemetry
import com.lumapro.camera.model.ManualCameraControls
import com.lumapro.camera.model.PhotoCaptureFormat
import com.lumapro.camera.model.ShutterAngle
import com.lumapro.camera.model.TimerMode
import com.lumapro.camera.model.VideoBitrate
import com.lumapro.camera.model.VideoEncoderType
import com.lumapro.camera.model.VideoFps
import com.lumapro.camera.model.VideoPipelineMode
import com.lumapro.camera.model.VideoQualityPreset
import com.lumapro.camera.model.ZebraLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.pow

data class LumaUiState(
    val lenses: List<LensInfo> = emptyList(),
    val selectedLensIndex: Int = 0,
    val mode: CameraMode = CameraMode.PHOTO,
    val photoFormat: PhotoCaptureFormat = PhotoCaptureFormat.XYDRI_SUPER_RES,
    val videoPipeline: VideoPipelineMode = VideoPipelineMode.GPU_LUT_LOG,
    val aspectRatio: AspectRatioMode = AspectRatioMode.RATIO_4_3,
    val videoQuality: VideoQualityPreset = VideoQualityPreset.UHD_4K,
    val videoFps: VideoFps = VideoFps.FPS_60,
    val videoBitrate: VideoBitrate = VideoBitrate.M150,
    val videoEncoder: VideoEncoderType = VideoEncoderType.HEVC_H265,
    val timerMode: TimerMode = TimerMode.OFF,
    val countdownSec: Int = 0,
    val grade: ColorGradeParams = ColorGradeParams(),
    val controls: ManualCameraControls = ManualCameraControls(),
    val telemetry: LiveTelemetry = LiveTelemetry(),
    val rootStatus: RootHalStatus = RootHalStatus(),
    val halSummary: String = "جاري فحص قدرات Camera2 HAL...",
    val nativeVulkanSummary: String = "جاري فحص Vulkan 1.3 NDK...",
    val vulkanEngineSummary: String = "جاري تهيئة Vulkan 1.3 Compute...",
    val autoRootBoostOnRec: Boolean = true,
    val isRecording: Boolean = false,
    val isProcessingPhoto: Boolean = false,
    val recordingSec: Int = 0,
    val shutterFlashTick: Long = 0L,
    val lastSavedUri: Uri? = null,
    val lastSavedThumb: Bitmap? = null,
    val toastMessage: String? = null,
) {
    val activeLens: LensInfo?
        get() = lenses.getOrNull(selectedLensIndex)
}

class LumaViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("lumapro_prefs", Context.MODE_PRIVATE)
    private val soundEngine = LumaSoundEngine(application).apply {
        enabled = prefs.getBoolean("camera_sounds_enabled", true)
    }

    private val _uiState = MutableStateFlow(
        LumaUiState(
            grade = ColorGradeParams(
                videoNaturalProfile = prefs.getBoolean("video_natural_profile", true),
            ),
            controls = ManualCameraControls(
                rawBurstFrames = prefs.getInt(
                    "raw_burst_frames",
                    ManualCameraControls.DEFAULT_RAW_BURST_FRAMES
                ).coerceIn(
                    ManualCameraControls.MIN_RAW_BURST_FRAMES,
                    ManualCameraControls.MAX_RAW_BURST_FRAMES
                ),
                hdrPlusEnhanced = prefs.getBoolean("hdr_plus_enhanced", true),
                cameraSoundsEnabled = prefs.getBoolean("camera_sounds_enabled", true),
            )
        )
    )
    val uiState: StateFlow<LumaUiState> = _uiState.asStateFlow()

    private var recTimerJob: Job? = null
    private var zoomAnimJob: Job? = null
    private var lastZoomTickRatio: Float = 1.0f
    private var lastFocusTickDist: Float = 0.0f

    private val audioMonitor = AudioLevelMonitor(viewModelScope) { db ->
        if (!_uiState.value.isRecording) {
            _uiState.update { it.copy(telemetry = it.telemetry.copy(audioDbLevel = db)) }
        }
    }

    private val horizonSensor = HorizonLevelSensor(application) { roll ->
        _uiState.update { it.copy(telemetry = it.telemetry.copy(rollDeg = roll)) }
    }

    private lateinit var cameraController: LumaCameraController

    val glEngine = CinemaGlEngine(
        onSurfaceTextureReady = { st -> cameraController.attachGlSurfaceTexture(st) },
        onHistogramReady = { bins, clip ->
            _uiState.update { it.copy(telemetry = it.telemetry.copy(histogramBins = bins, clippedHighlightsPct = clip)) }
        },
        onGlError = { err -> _uiState.update { it.copy(toastMessage = err) } }
    )

    init {
        cameraController = LumaCameraController(
            context = application,
            glEngine = glEngine,
            onStatus = { msg -> _uiState.update { it.copy(toastMessage = msg) } },
            onTelemetry = { iso, expNs ->
                _uiState.update { it.copy(telemetry = it.telemetry.copy(iso = iso, exposureNs = expNs)) }
            },
            onStreamResolutionChanged = { resLabel ->
                _uiState.update { it.copy(telemetry = it.telemetry.copy(actualStreamSizeLabel = resLabel)) }
            },
            onMediaSaved = { uri, thumb ->
                refreshFreeStorage()
                _uiState.update { it.copy(lastSavedUri = uri, lastSavedThumb = thumb ?: it.lastSavedThumb) }
            },
            onRecordingChanged = { rec -> onRecordingChanged(rec) },
            onBusyChanged = { busy -> _uiState.update { it.copy(isProcessingPhoto = busy) } }
        )
        glEngine.updateGradeParams(_uiState.value.grade)
        glEngine.setVideoMode(_uiState.value.mode.isVideo)
        glEngine.setHistogramEnabled(_uiState.value.controls.showHistogram)
        refreshLenses()
        refreshFreeStorage()
        horizonSensor.start()
        audioMonitor.start()
    }

    fun onPermissionsGranted() {
        refreshLenses()
        audioMonitor.start()
        openActiveLens()
    }

    fun onAppResumed() {
        horizonSensor.start()
        if (!_uiState.value.isRecording) {
            audioMonitor.start()
            openActiveLens()
        }
    }

    fun onAppPaused() {
        audioMonitor.stopSync()
        horizonSensor.stop()
        cameraController.stopRecordingIfNeeded()
    }

    fun refreshFreeStorage() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val stat = StatFs(Environment.getDataDirectory().path)
                val freeGb = stat.availableBytes.toFloat() / (1024f * 1024f * 1024f)
                _uiState.update { it.copy(telemetry = it.telemetry.copy(freeStorageGb = freeGb)) }
            } catch (_: Throwable) {}
        }
    }

    fun refreshLenses() {
        val detected = SensorInspector.inspectAllLenses(getApplication())
        _uiState.update { s ->
            val mainIdx = detected.indexOfFirst { !it.isFront && it.cameraId == "0" }.takeIf { it >= 0 } ?: 0
            s.copy(lenses = detected, selectedLensIndex = mainIdx)
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val report = SensorInspector.inspectDeviceHalCapabilities(getApplication())
                val vkSummary = NativeRawPipeline.probeVulkanSummary()
                val vkEngine = NativeRawPipeline.getVulkanEngineSummary()
                _uiState.update {
                    it.copy(
                        halSummary = report.compactBadgeSummary(),
                        nativeVulkanSummary = vkSummary,
                        vulkanEngineSummary = vkEngine,
                    )
                }
            } catch (e: Throwable) {
                _uiState.update { it.copy(halSummary = "HAL probe error: ${e.message}") }
            }
        }
    }

    fun onPreviewSurfaceReady(surface: Surface, width: Int, height: Int) {
        glEngine.start(surface, width, height)
        openActiveLens()
    }

    fun onPreviewSurfaceSizeChanged(width: Int, height: Int) {
        glEngine.updateDisplaySize(width, height)
    }

    fun onPreviewSurfaceDestroyed() {
        cameraController.releaseAll()
        glEngine.stop()
    }

    private fun openActiveLens() {
        val s = _uiState.value
        val lens = s.activeLens ?: return
        cameraController.configureAndOpen(
            lens = lens,
            mode = s.mode,
            photoFormat = s.photoFormat,
            videoPipeline = s.videoPipeline,
            controls = s.controls,
            videoQuality = s.videoQuality,
            aspectRatio = s.aspectRatio,
            videoFps = s.videoFps,
            videoBitrate = s.videoBitrate,
            encoder = s.videoEncoder,
        )
    }

    fun selectMode(mode: CameraMode) {
        if (_uiState.value.isRecording) return
        _uiState.update { s ->
            val nextAspect = when (mode) {
                CameraMode.CINEMA_LOG -> AspectRatioMode.RATIO_16_9
                CameraMode.VIDEO ->
                    if (s.aspectRatio == AspectRatioMode.RATIO_4_3) AspectRatioMode.RATIO_16_9 else s.aspectRatio
                else -> AspectRatioMode.RATIO_4_3
            }
            val nextPhotoFmt = when (mode) {
                CameraMode.ULTRA_50MP -> PhotoCaptureFormat.ULTRA_50MP
                CameraMode.NIGHT_MFNR -> PhotoCaptureFormat.XYDRI_RAW_HDR
                else -> PhotoCaptureFormat.XYDRI_SUPER_RES
            }
            val nextPipeline = when (mode) {
                CameraMode.CINEMA_LOG -> VideoPipelineMode.RAW_DIRECT_LOG
                CameraMode.VIDEO -> if (s.videoPipeline == VideoPipelineMode.RAW_DIRECT_LOG) VideoPipelineMode.GPU_LUT_LOG else s.videoPipeline
                else -> s.videoPipeline
            }
            val nextQuality = when (mode) {
                CameraMode.CINEMA_LOG -> VideoQualityPreset.QHD_27K // Silky 24-30fps RAW DirectLog default (user can tap 4K anytime!)
                CameraMode.VIDEO -> VideoQualityPreset.UHD_4K
                else -> s.videoQuality
            }
            val nextGrade = when (mode) {
                CameraMode.CINEMA_LOG -> s.grade.copy(preset = ColorPreset.APPLE_LOG, presetIntensity = 1.0f)
                CameraMode.VIDEO -> if (s.grade.preset.category.name == "LOG") {
                    s.grade.copy(
                        preset = ColorPreset.NATURAL,
                        videoNaturalProfile = prefs.getBoolean("video_natural_profile", true),
                    )
                } else s.grade
                else -> if (s.grade.preset.category.name == "LOG") s.grade.copy(preset = ColorPreset.NATURAL) else s.grade
            }
            val nextFps = when (mode) {
                CameraMode.CINEMA_LOG -> VideoFps.FPS_24
                CameraMode.VIDEO -> if (nextPipeline == VideoPipelineMode.RAW_DIRECT_LOG) VideoFps.FPS_30 else VideoFps.FPS_60
                else -> s.videoFps
            }

            glEngine.setVideoMode(mode.isVideo)
            glEngine.updateGradeParams(nextGrade)
            cameraController.updateModeOrFormat(
                mode = mode,
                photoFormat = nextPhotoFmt,
                videoPipeline = nextPipeline,
                videoQuality = nextQuality,
                aspectRatio = nextAspect,
                videoFps = nextFps,
                videoBitrate = s.videoBitrate,
                encoder = s.videoEncoder,
            )
            s.copy(
                mode = mode,
                photoFormat = nextPhotoFmt,
                videoPipeline = nextPipeline,
                videoQuality = nextQuality,
                aspectRatio = nextAspect,
                videoFps = nextFps,
                grade = nextGrade,
            )
        }
    }

    /**
     * Smooth 60fps exponential zoom animation (iPhone Cinema Zoom curve — ZERO sudden jumping during video recording!).
     */
    fun animateZoomTo(targetZoom: Float, durationMs: Long = 340L) {
        val s = _uiState.value
        val maxZ = s.activeLens?.maxDigitalZoom ?: 8f
        val toZ = targetZoom.coerceIn(1.0f, maxZ)
        val fromZ = s.controls.zoomRatio.coerceIn(1.0f, maxZ)
        zoomAnimJob?.cancel()
        if (abs(toZ - fromZ) < 0.015f) {
            updateControls { it.copy(zoomRatio = toZ) }
            return
        }
        zoomAnimJob = viewModelScope.launch {
            val steps = (durationMs / 16L).toInt().coerceIn(8, 45)
            val startRatio = fromZ.toDouble()
            val endRatio = toZ.toDouble()
            val ratioFactor = endRatio / startRatio
            for (i in 1..steps) {
                val t = i.toDouble() / steps.toDouble()
                // Smooth cubic ease-in-out
                val eased = if (t < 0.5) 4.0 * t * t * t else 1.0 - (-2.0 * t + 2.0).pow(3.0) / 2.0
                val curZ = (startRatio * ratioFactor.pow(eased)).toFloat().coerceIn(1.0f, maxZ)
                updateControls { it.copy(zoomRatio = curZ) }
                if (abs(curZ - lastZoomTickRatio) >= 0.14f) {
                    lastZoomTickRatio = curZ
                    soundEngine.playZoomTick(curZ)
                }
                if (i < steps) delay(16L)
            }
            updateControls { it.copy(zoomRatio = toZ) }
            lastZoomTickRatio = toZ
        }
    }

    /**
     * Continuous zoom wheel / slider control with tactile iOS precision ticks.
     */
    fun setZoomContinuous(targetZoom: Float) {
        zoomAnimJob?.cancel()
        val s = _uiState.value
        val maxZ = s.activeLens?.maxDigitalZoom ?: 8f
        val clamped = targetZoom.coerceIn(1.0f, maxZ)
        if (abs(clamped - lastZoomTickRatio) >= 0.09f) {
            lastZoomTickRatio = clamped
            soundEngine.playZoomTick(clamped)
        }
        updateControls { it.copy(zoomRatio = clamped) }
    }

    /**
     * Supports LIVE lens switching (0.6x <-> 1x <-> 2x <-> 3x) AND smooth animated zoom while recording!
     */
    fun selectZoomPreset(targetZoom: Float) {
        val s = _uiState.value
        val lenses = s.lenses

        // If recording in Direct 4K hardware mode, never swap physical CameraDevice (use smooth live animated zoom!)
        if (cameraController.isDirectHardwareRecording()) {
            if (targetZoom < 0.9f) {
                _uiState.update { it.copy(toastMessage = "للعدسة الواسعة أثناء التسجيل استخدم GPU 4K60") }
                return
            }
            animateZoomTo(targetZoom, durationMs = 360L)
            return
        }

        if (targetZoom < 0.9f) {
            val uwIdx = lenses.indexOfFirst { !it.isFront && it.zoomLabel == "0.6x" }
            if (uwIdx >= 0 && uwIdx != s.selectedLensIndex) {
                zoomAnimJob?.cancel()
                soundEngine.playLensSwitch()
                _uiState.update { it.copy(selectedLensIndex = uwIdx, controls = it.controls.copy(zoomRatio = 1.0f)) }
                lastZoomTickRatio = 1.0f
                openActiveLens()
                return
            }
        } else {
            val mainIdx = lenses.indexOfFirst { !it.isFront && it.cameraId == "0" }
            if (mainIdx >= 0 && mainIdx != s.selectedLensIndex && s.activeLens?.isFront != true) {
                zoomAnimJob?.cancel()
                soundEngine.playLensSwitch()
                _uiState.update { it.copy(selectedLensIndex = mainIdx, controls = it.controls.copy(zoomRatio = 1.0f)) }
                lastZoomTickRatio = 1.0f
                openActiveLens()
                if (targetZoom > 1.05f) {
                    animateZoomTo(targetZoom, durationMs = 300L)
                }
                return
            }
        }
        // Smooth animated zoom glide (slower & extra cinematic while recording video!)
        animateZoomTo(targetZoom, durationMs = if (s.isRecording) 420L else 280L)
    }

    /**
     * Supports LIVE front/back flip WHILE RECORDING in GPU mode without stopping MediaRecorder!
     */
    fun flipFrontBack() {
        if (cameraController.isDirectHardwareRecording()) {
            _uiState.update { it.copy(toastMessage = "لقلب الكاميرا أثناء التسجيل اختر وضع GPU 4K60") }
            return
        }
        val s = _uiState.value
        val currentIsFront = s.activeLens?.isFront == true
        val targetIdx = if (currentIsFront) {
            s.lenses.indexOfFirst { !it.isFront && it.cameraId == "0" }.takeIf { it >= 0 }
                ?: s.lenses.indexOfFirst { !it.isFront }
        } else {
            s.lenses.indexOfFirst { it.isFront }
        }
        if (targetIdx >= 0 && targetIdx != s.selectedLensIndex) {
            zoomAnimJob?.cancel()
            soundEngine.playLensSwitch()
            _uiState.update { it.copy(selectedLensIndex = targetIdx, controls = it.controls.copy(zoomRatio = 1.0f)) }
            lastZoomTickRatio = 1.0f
            openActiveLens()
        }
    }

    fun setVideoPipeline(pipeline: VideoPipelineMode) {
        if (_uiState.value.isRecording) return
        _uiState.update { s ->
            cameraController.updateModeOrFormat(s.mode, s.photoFormat, pipeline, s.videoQuality, s.aspectRatio, s.videoFps, s.videoBitrate, s.videoEncoder)
            s.copy(videoPipeline = pipeline)
        }
    }

    fun setPhotoFormat(fmt: PhotoCaptureFormat) {
        _uiState.update { s ->
            cameraController.updateModeOrFormat(s.mode, fmt, s.videoPipeline, s.videoQuality, s.aspectRatio, s.videoFps, s.videoBitrate, s.videoEncoder)
            s.copy(photoFormat = fmt)
        }
    }

    fun setAspectRatio(ratio: AspectRatioMode) {
        if (_uiState.value.isRecording) return
        _uiState.update { s ->
            cameraController.updateModeOrFormat(s.mode, s.photoFormat, s.videoPipeline, s.videoQuality, ratio, s.videoFps, s.videoBitrate, s.videoEncoder)
            s.copy(aspectRatio = ratio)
        }
    }

    fun setVideoQuality(q: VideoQualityPreset) {
        if (_uiState.value.isRecording) return
        _uiState.update { s ->
            cameraController.updateModeOrFormat(s.mode, s.photoFormat, s.videoPipeline, q, s.aspectRatio, s.videoFps, s.videoBitrate, s.videoEncoder)
            s.copy(videoQuality = q)
        }
    }

    fun setVideoFps(fps: VideoFps) {
        if (_uiState.value.isRecording) return
        _uiState.update { s ->
            cameraController.updateModeOrFormat(s.mode, s.photoFormat, s.videoPipeline, s.videoQuality, s.aspectRatio, fps, s.videoBitrate, s.videoEncoder)
            s.copy(videoFps = fps)
        }
    }

    fun setVideoBitrate(b: VideoBitrate) {
        if (_uiState.value.isRecording) return
        _uiState.update { s ->
            cameraController.updateModeOrFormat(s.mode, s.photoFormat, s.videoPipeline, s.videoQuality, s.aspectRatio, s.videoFps, b, s.videoEncoder)
            s.copy(videoBitrate = b)
        }
    }

    fun setVideoEncoder(e: VideoEncoderType) {
        if (_uiState.value.isRecording) return
        _uiState.update { s ->
            cameraController.updateModeOrFormat(s.mode, s.photoFormat, s.videoPipeline, s.videoQuality, s.aspectRatio, s.videoFps, s.videoBitrate, e)
            s.copy(videoEncoder = e)
        }
    }

    fun setShutterAngle(angle: ShutterAngle) {
        updateControls { it.copy(autoExposure = false, useShutterAngle = true, shutterAngle = angle) }
    }

    fun updateGrade(transform: (ColorGradeParams) -> ColorGradeParams) {
        _uiState.update { s ->
            val updated = transform(s.grade)
            if (updated.videoNaturalProfile != s.grade.videoNaturalProfile) {
                prefs.edit().putBoolean("video_natural_profile", updated.videoNaturalProfile).apply()
            }
            glEngine.updateGradeParams(updated)
            s.copy(grade = updated)
        }
    }

    fun selectVideoColorProfile(preset: ColorPreset, naturalNeutral: Boolean) {
        soundEngine.playUiTap()
        updateGrade { g ->
            g.copy(
                preset = preset,
                videoNaturalProfile = if (preset == ColorPreset.NATURAL) naturalNeutral else g.videoNaturalProfile,
                presetIntensity = if (preset == ColorPreset.NATURAL) g.presetIntensity else 0.90f,
            )
        }
    }

    fun toggleVideoNaturalProfile() {
        soundEngine.playUiTap()
        updateGrade { g ->
            if (g.preset != ColorPreset.NATURAL) {
                g.copy(preset = ColorPreset.NATURAL, videoNaturalProfile = true)
            } else {
                g.copy(videoNaturalProfile = !g.videoNaturalProfile)
            }
        }
    }

    fun resetGradeAdjustments() {
        updateGrade {
            it.copy(
                preset = ColorPreset.NATURAL,
                skinToneGuard = false,
                denoise = 0.15f,
                sharpness = 0.0f,
                tone = 0f,
                warmth = 0f,
                contrast = 0f,
                saturation = 0f,
                vibrance = 0f,
                shadows = 0f,
                highlights = 0f,
                grain = 0f,
                vignette = 0f,
            )
        }
    }

    fun importCubeLut(uri: Uri) {
        viewModelScope.launch {
            try {
                val lut = withContext(Dispatchers.IO) {
                    CubeLutParser.parseFromUri(getApplication(), uri).also { parsed ->
                        NativeRawPipeline.setVulkanCustomLut3D(parsed)
                    }
                }
                glEngine.loadCustomLut(lut)
                updateGrade { it.copy(activeLutName = lut.name, lutIntensity = 0.85f) }
                _uiState.update { it.copy(toastMessage = "تم تفعيل 3D LUT (Vulkan + Live): ${lut.name} ✓") }
            } catch (e: Exception) {
                _uiState.update { it.copy(toastMessage = "خطأ في ملف LUT: ${e.message}") }
            }
        }
    }

    fun clearCustomLut() {
        glEngine.loadCustomLut(null)
        viewModelScope.launch(Dispatchers.IO) {
            NativeRawPipeline.setVulkanCustomLut3D(null)
        }
        updateGrade { it.copy(activeLutName = null) }
    }

    fun updateControls(transform: (ManualCameraControls) -> ManualCameraControls) {
        _uiState.update { s ->
            val rawUpdated = transform(s.controls)
            val clampedFrames = rawUpdated.rawBurstFrames.coerceIn(
                ManualCameraControls.MIN_RAW_BURST_FRAMES,
                ManualCameraControls.MAX_RAW_BURST_FRAMES
            )
            val updated = if (clampedFrames != rawUpdated.rawBurstFrames) {
                rawUpdated.copy(rawBurstFrames = clampedFrames)
            } else rawUpdated
            if (updated.rawBurstFrames != s.controls.rawBurstFrames) {
                prefs.edit().putInt("raw_burst_frames", updated.rawBurstFrames).apply()
            }
            if (updated.cameraSoundsEnabled != s.controls.cameraSoundsEnabled) {
                prefs.edit().putBoolean("camera_sounds_enabled", updated.cameraSoundsEnabled).apply()
                soundEngine.enabled = updated.cameraSoundsEnabled
            }
            if (updated.hdrPlusEnhanced != s.controls.hdrPlusEnhanced) {
                prefs.edit().putBoolean("hdr_plus_enhanced", updated.hdrPlusEnhanced).apply()
            }
            glEngine.setHistogramEnabled(updated.showHistogram)
            cameraController.updateControls(updated)
            s.copy(controls = updated)
        }
    }

    fun playUiTap() {
        soundEngine.playUiTap()
    }

    fun toggleHdrPlus() {
        soundEngine.playUiTap()
        updateControls { it.copy(hdrPlusEnhanced = !it.hdrPlusEnhanced) }
    }

    fun toggleFocusMode() {
        val nextAuto = !_uiState.value.controls.autoFocus
        val maxF = (_uiState.value.activeLens?.minFocusDistance ?: 10f).coerceAtLeast(1f)
        val curDist = _uiState.value.controls.focusDistance.coerceIn(0f, maxF)
        soundEngine.playFocusDepthTick(if (nextAuto) 0.1f else (curDist / maxF))
        updateControls { it.copy(autoFocus = nextAuto) }
    }

    fun setManualFocusDistance(dist: Float) {
        val maxF = (_uiState.value.activeLens?.minFocusDistance ?: 10f).coerceAtLeast(1f)
        val clamped = dist.coerceIn(0f, maxF)
        if (abs(clamped - lastFocusTickDist) >= maxF * 0.03f) {
            lastFocusTickDist = clamped
            soundEngine.playFocusDepthTick(clamped / maxF)
        }
        updateControls { it.copy(autoFocus = false, focusDistance = clamped) }
    }

    fun toggleAwb() {
        soundEngine.playUiTap()
        updateControls { it.copy(wbAuto = !it.wbAuto) }
    }

    fun setWbKelvin(kelvin: Int) {
        val clamped = kelvin.coerceIn(2500, 8500)
        if (abs(clamped - _uiState.value.controls.wbKelvin) >= 150) {
            soundEngine.playZoomTick(1.5f)
        }
        updateControls { it.copy(wbAuto = false, wbKelvin = clamped) }
    }

    private var timerJob: Job? = null

    fun cycleTimerMode() {
        soundEngine.playUiTap()
        _uiState.update { s ->
            val next = when (s.timerMode) {
                TimerMode.OFF -> TimerMode.T3S
                TimerMode.T3S -> TimerMode.T10S
                TimerMode.T10S -> TimerMode.OFF
            }
            s.copy(timerMode = next)
        }
    }

    fun onPinchZoom(scaleFactor: Float) {
        zoomAnimJob?.cancel()
        val s = _uiState.value
        val maxZ = s.activeLens?.maxDigitalZoom ?: 10f
        val nextZ = (s.controls.zoomRatio * scaleFactor).coerceIn(1.0f, maxZ)
        if (abs(nextZ - lastZoomTickRatio) >= 0.12f) {
            lastZoomTickRatio = nextZ
            soundEngine.playZoomTick(nextZ)
        }
        updateControls { it.copy(zoomRatio = nextZ) }
    }

    fun tapToFocus(normX: Float, normY: Float) {
        if (!_uiState.value.controls.autoFocus) {
            updateControls { it.copy(autoFocus = true) }
        }
        soundEngine.playFocusLock()
        cameraController.tapToFocus(normX, normY)
    }

    fun onShutterClick() {
        val s = _uiState.value
        if (s.mode.isVideo) {
            if (!s.isRecording) {
                audioMonitor.stopSync()
                soundEngine.playVideoStart()
            }
            cameraController.toggleRecording()
        } else {
            val sec = s.timerMode.seconds
            if (sec > 0 && s.countdownSec == 0) {
                timerJob?.cancel()
                timerJob = viewModelScope.launch {
                    for (rem in sec downTo 1) {
                        _uiState.update { it.copy(countdownSec = rem) }
                        soundEngine.playUiTap()
                        delay(1000L)
                    }
                    _uiState.update { it.copy(countdownSec = 0, shutterFlashTick = System.currentTimeMillis()) }
                    soundEngine.playShutter()
                    cameraController.capturePhoto()
                }
            } else {
                timerJob?.cancel()
                _uiState.update { it.copy(countdownSec = 0, shutterFlashTick = System.currentTimeMillis()) }
                soundEngine.playShutter()
                cameraController.capturePhoto()
            }
        }
    }

    fun setAutoRootBoostOnRec(enabled: Boolean) {
        _uiState.update { it.copy(autoRootBoostOnRec = enabled) }
    }

    fun inspectRootHal() {
        viewModelScope.launch(Dispatchers.IO) {
            val st = RodinRootHalBridge.inspectRootAndHalStatus()
            _uiState.update { it.copy(rootStatus = st, toastMessage = st.lastActionLog) }
        }
    }

    fun exportHalDiagnostics() {
        viewModelScope.launch(Dispatchers.IO) {
            val (msg, _) = RodinRootHalBridge.exportHalDiagnosticReport(getApplication())
            val summary = try {
                SensorInspector.inspectDeviceHalCapabilities(getApplication()).compactBadgeSummary()
            } catch (_: Throwable) {
                _uiState.value.halSummary
            }
            val vkSummary = NativeRawPipeline.probeVulkanSummary()
            val vkEngine = NativeRawPipeline.getVulkanEngineSummary()
            _uiState.update {
                it.copy(
                    halSummary = summary,
                    nativeVulkanSummary = vkSummary,
                    vulkanEngineSummary = vkEngine,
                    toastMessage = msg,
                )
            }
        }
    }

    fun copyHalDiagnosticsToClipboard() {
        viewModelScope.launch(Dispatchers.IO) {
            val (halReport, text) = RodinRootHalBridge.buildFullDiagnosticReport(getApplication())
            val vkSummary = NativeRawPipeline.probeVulkanSummary()
            val vkEngine = NativeRawPipeline.getVulkanEngineSummary()
            withContext(Dispatchers.Main) {
                val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("LumaPro Phase 4 HAL & Vulkan Report", text))
            }
            _uiState.update {
                it.copy(
                    halSummary = halReport.compactBadgeSummary(),
                    nativeVulkanSummary = vkSummary,
                    vulkanEngineSummary = vkEngine,
                    toastMessage = "تم نسخ تقرير Phase 4 HAL + Vulkan بالكامل (${text.length} حرف) ✓"
                )
            }
        }
    }

    private fun onRecordingChanged(recording: Boolean) {
        val wasRecording = _uiState.value.isRecording
        soundEngine.isVideoRecording = recording
        if (!recording && wasRecording) {
            soundEngine.playVideoStop()
        }
        _uiState.update { it.copy(isRecording = recording, recordingSec = if (recording) 0 else it.recordingSec) }
        recTimerJob?.cancel()
        if (recording) {
            if (_uiState.value.autoRootBoostOnRec && _uiState.value.rootStatus.rootGranted) {
                viewModelScope.launch(Dispatchers.IO) {
                    val res = RodinRootHalBridge.applyRecordingPriorityBoost()
                    _uiState.update { it.copy(rootStatus = it.rootStatus.copy(lastActionLog = res)) }
                }
            }
            recTimerJob = viewModelScope.launch {
                var ticks = 0
                while (true) {
                    delay(125L)
                    ticks++
                    val recDb = cameraController.readRecordingAudioDb()
                    _uiState.update { s ->
                        s.copy(
                            recordingSec = if (ticks % 8 == 0) s.recordingSec + 1 else s.recordingSec,
                            telemetry = if (recDb != null) s.telemetry.copy(audioDbLevel = recDb) else s.telemetry
                        )
                    }
                }
            }
        } else {
            audioMonitor.start()
        }
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    override fun onCleared() {
        super.onCleared()
        zoomAnimJob?.cancel()
        soundEngine.release()
        audioMonitor.stopSync()
        horizonSensor.stop()
        cameraController.releaseAll()
        glEngine.stop()
    }
}
