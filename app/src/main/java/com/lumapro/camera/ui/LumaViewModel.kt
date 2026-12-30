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
import com.lumapro.camera.camera.AiSceneAdvisor
import com.lumapro.camera.camera.AudioLevelMonitor
import com.lumapro.camera.camera.HorizonLevelSensor
import com.lumapro.camera.camera.LiveTrackingOverlay
import com.lumapro.camera.camera.LumaCameraController
import com.lumapro.camera.camera.LumaSoundEngine
import com.lumapro.camera.camera.NativeRawPipeline
import com.lumapro.camera.camera.RodinFeatureStatus
import com.lumapro.camera.camera.RodinNativeFeatureRegistry
import com.lumapro.camera.camera.RodinRootHalBridge
import com.lumapro.camera.camera.RootHalStatus
import com.lumapro.camera.camera.SensorInspector
import com.lumapro.camera.gl.BuiltInLutRegistry
import com.lumapro.camera.gl.CinemaGlEngine
import com.lumapro.camera.gl.CubeLutParser
import com.lumapro.camera.model.AiSceneSuggestion
import com.lumapro.camera.model.AntibandingMode
import com.lumapro.camera.model.AspectRatioMode
import com.lumapro.camera.model.CameraMode
import com.lumapro.camera.model.ColorGradeParams
import com.lumapro.camera.model.ColorPreset
import com.lumapro.camera.model.CustomCameraPreset
import com.lumapro.camera.model.GridStyle
import com.lumapro.camera.model.HdrMode
import com.lumapro.camera.model.LensInfo
import com.lumapro.camera.model.LiveTelemetry
import com.lumapro.camera.model.LongExposureDuration
import com.lumapro.camera.model.ManualCameraControls
import com.lumapro.camera.model.NightModeSetting
import com.lumapro.camera.model.PhotoCaptureFormat
import com.lumapro.camera.model.PhotographicStylePalette
import com.lumapro.camera.model.PortraitBokehShape
import com.lumapro.camera.model.PortraitEngineMode
import com.lumapro.camera.model.PortraitLightingMode
import com.lumapro.camera.model.PreserveSettingsConfig
import com.lumapro.camera.model.SceneSuggestionType
import com.lumapro.camera.model.ShotQueueStatus
import com.lumapro.camera.model.ShutterAngle
import com.lumapro.camera.model.TimerMode
import com.lumapro.camera.model.TopBarTool
import com.lumapro.camera.model.VideoBitrate
import com.lumapro.camera.model.VideoEncoderType
import com.lumapro.camera.model.VideoFps
import com.lumapro.camera.model.VideoPipelineMode
import com.lumapro.camera.model.VideoQualityPreset
import com.lumapro.camera.model.VolumeKeyAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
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
    val shotQueue: ShotQueueStatus = ShotQueueStatus(),
    val recordingSec: Int = 0,
    val shutterFlashTick: Long = 0L,
    val postviewPopTick: Long = 0L,
    val deviceOrientationDeg: Int = 0,
    val topBarTools: List<TopBarTool> = TopBarTool.DEFAULT_ORDER,
    val customPresets: List<CustomCameraPreset> = CustomCameraPreset.defaults(),
    val activeCustomSlot: Int? = null,
    val preserveConfig: PreserveSettingsConfig = PreserveSettingsConfig(),
    val mfLoupeActive: Boolean = false,
    val mfLoupePreferredZoom: Float = 2.0f,
    val activeSceneSuggestion: AiSceneSuggestion? = null,
    val trackingOverlay: LiveTrackingOverlay = LiveTrackingOverlay(),
    val nativeFeatures: List<RodinFeatureStatus> = RodinNativeFeatureRegistry.snapshotList(),
    val lensDirtyDismissedUntilMs: Long = 0L,
    val lastSavedUri: Uri? = null,
    val lastSavedThumb: Bitmap? = null,
    val cornerStatusText: String? = null,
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
    private val aiSceneAdvisor = AiSceneAdvisor()

    private val _uiState: MutableStateFlow<LumaUiState>
    val uiState: StateFlow<LumaUiState>

    private var recTimerJob: Job? = null
    private var zoomAnimJob: Job? = null
    private var cornerPillJob: Job? = null
    private var lastZoomTickRatio: Float = 1.0f
    private var lastFocusTickDist: Float = 0.0f
    private var wasHorizonLevel: Boolean = false

    private val audioMonitor = AudioLevelMonitor(viewModelScope) { dbL, dbR ->
        if (!_uiState.value.isRecording) {
            _uiState.update {
                it.copy(
                    telemetry = it.telemetry.copy(
                        audioDbLevel = maxOf(dbL, dbR),
                        audioDbLeft = dbL,
                        audioDbRight = dbR,
                    )
                )
            }
        }
    }

    private val horizonSensor = HorizonLevelSensor(application) { roll, pitch, tripodStable ->
        val isNowLevel = abs(roll) <= 0.85f && abs(pitch) <= 14f
        if (isNowLevel && !wasHorizonLevel && _uiState.value.controls.showLevel) {
            soundEngine.playLevelSnap()
        }
        wasHorizonLevel = isNowLevel
        if (::cameraController.isInitialized) {
            cameraController.setTripodStable(tripodStable)
        }
        _uiState.update {
            it.copy(
                telemetry = it.telemetry.copy(
                    rollDeg = roll,
                    pitchDeg = pitch,
                    isTripodStable = tripodStable,
                )
            )
        }
    }

    private lateinit var cameraController: LumaCameraController

    val glEngine = CinemaGlEngine(
        onSurfaceTextureReady = { st -> cameraController.attachGlSurfaceTexture(st) },
        onHistogramReady = { bins, clip ->
            _uiState.update {
                it.copy(
                    telemetry = it.telemetry.copy(
                        histogramBins = bins,
                        clippedHighlightsPct = clip,
                        histogramSource = "PBO",
                    )
                )
            }
        },
        onGlError = { err -> _uiState.update { it.copy(toastMessage = err) } }
    )

    init {
        val preserve = loadPreserveConfig()
        val restoredMode = if (preserve.preserveMode) {
            val saved = prefs.getString("last_mode", CameraMode.PHOTO.name)
            CameraMode.entries.firstOrNull { it.name == saved } ?: CameraMode.PHOTO
        } else CameraMode.PHOTO

        val restoredPreset = if (preserve.preserveStyleAndLut) {
            val saved = prefs.getString("last_preset", ColorPreset.NATURAL.name)
            ColorPreset.entries.firstOrNull { it.name == saved } ?: ColorPreset.NATURAL
        } else ColorPreset.NATURAL

        val restoredVideoNatural = if (preserve.preserveVideoNatural) {
            prefs.getBoolean("video_natural_profile", true)
        } else true

        val restoredEv = if (preserve.preserveExposure) prefs.getInt("last_ev", 0) else 0
        val restoredAutoExp = if (preserve.preserveProControls) prefs.getBoolean("last_auto_exp", true) else true
        val restoredIso = if (preserve.preserveProControls) prefs.getInt("last_iso", 100) else 100
        val restoredWbAuto = if (preserve.preserveProControls) prefs.getBoolean("last_wb_auto", true) else true
        val restoredWbKelvin = if (preserve.preserveProControls) prefs.getInt("last_wb_kelvin", 5500) else 5500
        val restoredWbTint = if (preserve.preserveProControls) prefs.getFloat("last_wb_tint", 0f) else 0f

        val savedGridStyle = GridStyle.entries.firstOrNull {
            it.name == prefs.getString("grid_style", GridStyle.THIRDS.name)
        } ?: GridStyle.THIRDS
        val savedAntibanding = AntibandingMode.entries.firstOrNull {
            it.name == prefs.getString("antibanding", AntibandingMode.AUTO.name)
        } ?: AntibandingMode.AUTO
        val savedVolKey = VolumeKeyAction.entries.firstOrNull {
            it.name == prefs.getString("volume_key_action", VolumeKeyAction.SHUTTER.name)
        } ?: VolumeKeyAction.SHUTTER
        val savedHdrMode = HdrMode.entries.firstOrNull {
            it.name == prefs.getString("hdr_mode", HdrMode.HDR_PLUS.name)
        } ?: HdrMode.HDR_PLUS
        val savedNightMode = NightModeSetting.entries.firstOrNull {
            it.name == prefs.getString("night_mode_setting", NightModeSetting.AUTO.name)
        } ?: NightModeSetting.AUTO
        val savedLongExp = LongExposureDuration.entries.firstOrNull {
            it.name == prefs.getString("long_exp_duration", LongExposureDuration.S2.name)
        } ?: LongExposureDuration.S2

        val initialAspect = when (restoredMode) {
            CameraMode.CINEMA_LOG, CameraMode.VIDEO -> AspectRatioMode.RATIO_16_9
            else -> AspectRatioMode.RATIO_4_3
        }
        val initialPhotoFmt = when (restoredMode) {
            CameraMode.ULTRA_50MP -> PhotoCaptureFormat.ULTRA_50MP
            CameraMode.NIGHT_MFNR -> PhotoCaptureFormat.XYDRI_RAW_HDR
            else -> PhotoCaptureFormat.XYDRI_SUPER_RES
        }

        val isNat = restoredPreset == ColorPreset.NATURAL
        _uiState = MutableStateFlow(
            LumaUiState(
                mode = restoredMode,
                photoFormat = initialPhotoFmt,
                aspectRatio = initialAspect,
                topBarTools = loadTopBarTools(),
                customPresets = loadCustomPresets(),
                preserveConfig = preserve,
                grade = ColorGradeParams(
                    preset = restoredPreset,
                    presetIntensity = if (isNat) 0.90f else 0.92f,
                    videoNaturalProfile = restoredVideoNatural,
                    vignette = if (isNat) 0f else restoredPreset.defaultVignette,
                    grain = if (isNat) 0f else restoredPreset.defaultGrain,
                    halation = if (isNat) 0f else restoredPreset.defaultHalation,
                ),
                controls = ManualCameraControls(
                    autoExposure = restoredAutoExp,
                    iso = restoredIso,
                    evCompensation = restoredEv,
                    wbAuto = restoredWbAuto,
                    wbKelvin = restoredWbKelvin,
                    wbTint = restoredWbTint,
                    showGrid = savedGridStyle != GridStyle.OFF,
                    gridStyle = savedGridStyle,
                    viewOutsideFrame = prefs.getBoolean("view_outside_frame", true),
                    showDebugTelemetry = prefs.getBoolean("show_debug_telemetry", false),
                    antibanding = savedAntibanding,
                    volumeKeyAction = savedVolKey,
                    zslPreBufferEnabled = prefs.getBoolean("zsl_prebuffer", false),
                    ultraHdrEnabled = prefs.getBoolean("ultra_hdr_enabled", true),
                    mergedMultiFrameDng = prefs.getBoolean("merged_multi_frame_dng", true),
                    faceAwareMetering = prefs.getBoolean("face_aware_metering", true),
                    nightModeSetting = savedNightMode,
                    longExposureDuration = savedLongExp,
                    motionPhotoEnabled = prefs.getBoolean("motion_photo_enabled", false),
                    cameraFrameEnabled = prefs.getBoolean("camera_frame_enabled", false),
                    cameraFrameSignature = prefs.getString("camera_frame_signature", "POCO X7 Pro · LumaPro")
                        ?: "POCO X7 Pro · LumaPro",
                    aiSceneAdvisorEnabled = prefs.getBoolean("ai_scene_advisor_enabled", true),
                    lightFastUiEnabled = prefs.getBoolean("light_fast_ui_enabled", false),
                    hdrMode = savedHdrMode,
                    rawBurstFrames = prefs.getInt(
                        "raw_burst_frames",
                        ManualCameraControls.DEFAULT_RAW_BURST_FRAMES
                    ).coerceIn(
                        ManualCameraControls.MIN_RAW_BURST_FRAMES,
                        ManualCameraControls.MAX_RAW_BURST_FRAMES
                    ),
                    hdrPlusEnhanced = savedHdrMode == HdrMode.HDR_PLUS || savedHdrMode == HdrMode.HDR_PLUS_ENHANCED,
                    cameraSoundsEnabled = prefs.getBoolean("camera_sounds_enabled", true),
                )
            )
        )
        uiState = _uiState.asStateFlow()

        cameraController = LumaCameraController(
            context = application,
            glEngine = glEngine,
            onStatus = { msg, isDebugOrInfo ->
                if (!isDebugOrInfo || _uiState.value.controls.showDebugTelemetry) {
                    _uiState.update { it.copy(toastMessage = msg) }
                } else {
                    showMinimalCornerStatus(msg)
                }
            },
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
            onBusyChanged = { busy -> _uiState.update { it.copy(isProcessingPhoto = busy) } },
            onQueueChanged = { q ->
                _uiState.update { it.copy(shotQueue = q, isProcessingPhoto = q.isBusy) }
            },
            onHardwareHistogram = { bins, clip, source ->
                _uiState.update {
                    it.copy(
                        telemetry = it.telemetry.copy(
                            histogramBins = bins,
                            clippedHighlightsPct = clip,
                            histogramSource = source,
                        )
                    )
                }
            },
            onInstantPostview = { bmp ->
                _uiState.update {
                    it.copy(
                        lastSavedThumb = bmp,
                        postviewPopTick = System.currentTimeMillis(),
                    )
                }
            },
            onThermalOrFaceUpdate = { thermal, faces ->
                _uiState.update {
                    it.copy(
                        telemetry = it.telemetry.copy(
                            thermalStatus = thermal,
                            detectedFaceCount = faces,
                        )
                    )
                }
            },
            onCaptureStageChanged = { stage, collected, target ->
                _uiState.update {
                    it.copy(
                        telemetry = it.telemetry.copy(
                            captureStage = stage,
                            captureFramesCollected = collected,
                            captureFramesTarget = target,
                        )
                    )
                }
            },
            onBurstCollectedHaptic = { soundEngine.playCaptureDoneHaptic() },
            onSceneSignalsUpdate = { signals, autoNightRec, zslCount, probeSummary ->
                val cur = _uiState.value
                val suggestion = aiSceneAdvisor.evaluate(
                    enabled = cur.controls.aiSceneAdvisorEnabled,
                    currentMode = cur.mode,
                    hal = signals,
                )
                _uiState.update {
                    it.copy(
                        activeSceneSuggestion = suggestion,
                        telemetry = it.telemetry.copy(
                            autoNightRecommended = autoNightRec,
                            zslBufferedFrames = zslCount,
                            vendorProbeLiveSummary = probeSummary,
                            lensDirtyDetected = signals.lensDirtyDetected,
                        )
                    )
                }
            },
            onTrackingOverlayUpdate = { overlay ->
                _uiState.update { it.copy(trackingOverlay = overlay) }
            },
            onNativeFeaturesUpdated = { statuses ->
                _uiState.update { it.copy(nativeFeatures = statuses) }
            },
            onSkinSmoothFallbackChanged = { fallbackAmt ->
                _uiState.update { s ->
                    val nextGrade = s.grade.copy(skinSmoothFallback = fallbackAmt)
                    glEngine.updateGradeParams(nextGrade)
                    s.copy(grade = nextGrade)
                }
            },
        )
        glEngine.updateGradeParams(_uiState.value.grade)
        glEngine.setVideoMode(_uiState.value.mode.isVideo)
        glEngine.setHistogramEnabled(_uiState.value.controls.showHistogram)
        glEngine.setSceneFrameMetricsListener(_uiState.value.controls.aiSceneAdvisorEnabled) { metrics ->
            aiSceneAdvisor.updateFrameMetrics(metrics)
        }
        if (restoredPreset.assetLutPath != null) {
            loadPresetLutAsync(restoredPreset)
        }
        refreshLenses()
        refreshFreeStorage()
        horizonSensor.start()
        audioMonitor.start()
    }

    private fun showMinimalCornerStatus(msg: String) {
        cornerPillJob?.cancel()
        _uiState.update { it.copy(cornerStatusText = msg) }
        cornerPillJob = viewModelScope.launch {
            delay(1750L)
            _uiState.update { it.copy(cornerStatusText = null) }
        }
    }

    private fun loadPreserveConfig(): PreserveSettingsConfig = PreserveSettingsConfig(
        preserveMode = prefs.getBoolean("preserve_mode", true),
        preserveExposure = prefs.getBoolean("preserve_exposure", false),
        preserveStyleAndLut = prefs.getBoolean("preserve_style_lut", true),
        preserveProControls = prefs.getBoolean("preserve_pro_controls", false),
        preserveVideoNatural = prefs.getBoolean("preserve_video_natural", true),
    )

    private fun loadTopBarTools(): List<TopBarTool> {
        val raw = prefs.getString("top_bar_tools", null) ?: return TopBarTool.DEFAULT_ORDER
        val parsed = raw.split(",").mapNotNull { TopBarTool.fromId(it.trim()) }.distinct()
        return parsed.ifEmpty { TopBarTool.DEFAULT_ORDER }
    }

    private fun saveTopBarTools(tools: List<TopBarTool>) {
        prefs.edit().putString("top_bar_tools", tools.joinToString(",") { it.id }).apply()
    }

    private fun loadCustomPresets(): List<CustomCameraPreset> {
        val defaults = CustomCameraPreset.defaults()
        val raw = prefs.getString("custom_presets_json", null) ?: return defaults
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<CustomCameraPreset>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    CustomCameraPreset(
                        slotId = o.optInt("slotId", i + 1),
                        name = o.optString("name", "C${i + 1}"),
                        mode = CameraMode.entries.firstOrNull { it.name == o.optString("mode") } ?: CameraMode.PHOTO,
                        photoFormat = PhotoCaptureFormat.entries.firstOrNull { it.name == o.optString("photoFormat") }
                            ?: PhotoCaptureFormat.XYDRI_SUPER_RES,
                        zoomRatio = o.optDouble("zoomRatio", 1.0).toFloat().coerceIn(1f, 10f),
                        useUltrawide = o.optBoolean("useUltrawide", false),
                        preset = ColorPreset.entries.firstOrNull { it.name == o.optString("preset") } ?: ColorPreset.NATURAL,
                        presetIntensity = o.optDouble("presetIntensity", 0.85).toFloat().coerceIn(0f, 1f),
                        videoNaturalProfile = o.optBoolean("videoNaturalProfile", true),
                        evCompensation = o.optInt("evCompensation", 0),
                        hdrPlusEnhanced = o.optBoolean("hdrPlusEnhanced", true),
                        rawBurstFrames = o.optInt("rawBurstFrames", ManualCameraControls.DEFAULT_RAW_BURST_FRAMES)
                            .coerceIn(ManualCameraControls.MIN_RAW_BURST_FRAMES, ManualCameraControls.MAX_RAW_BURST_FRAMES),
                        videoQuality = VideoQualityPreset.entries.firstOrNull { it.name == o.optString("videoQuality") }
                            ?: VideoQualityPreset.UHD_4K,
                        videoFps = VideoFps.entries.firstOrNull { it.name == o.optString("videoFps") } ?: VideoFps.FPS_60,
                    )
                )
            }
            if (list.size == 3) list else defaults
        } catch (_: Throwable) {
            defaults
        }
    }

    private fun saveCustomPresets(presets: List<CustomCameraPreset>) {
        try {
            val arr = JSONArray()
            presets.forEach { p ->
                arr.put(
                    JSONObject().apply {
                        put("slotId", p.slotId)
                        put("name", p.name)
                        put("mode", p.mode.name)
                        put("photoFormat", p.photoFormat.name)
                        put("zoomRatio", p.zoomRatio.toDouble())
                        put("useUltrawide", p.useUltrawide)
                        put("preset", p.preset.name)
                        put("presetIntensity", p.presetIntensity.toDouble())
                        put("videoNaturalProfile", p.videoNaturalProfile)
                        put("evCompensation", p.evCompensation)
                        put("hdrPlusEnhanced", p.hdrPlusEnhanced)
                        put("rawBurstFrames", p.rawBurstFrames)
                        put("videoQuality", p.videoQuality.name)
                        put("videoFps", p.videoFps.name)
                    }
                )
            }
            prefs.edit().putString("custom_presets_json", arr.toString()).apply()
        } catch (_: Throwable) {}
    }

    fun onDeviceOrientationChanged(deg: Int) {
        if (_uiState.value.deviceOrientationDeg != deg) {
            _uiState.update { it.copy(deviceOrientationDeg = deg) }
        }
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

    fun stepModeBySwipe(delta: Int) {
        if (_uiState.value.isRecording) return
        val modes = CameraMode.entries
        val curIdx = modes.indexOf(_uiState.value.mode)
        if (curIdx < 0) return
        val nextIdx = (curIdx + delta).coerceIn(0, modes.lastIndex)
        if (nextIdx != curIdx) {
            soundEngine.playUiTap()
            selectMode(modes[nextIdx])
        }
    }

    fun selectMode(mode: CameraMode) {
        if (_uiState.value.isRecording) return
        prefs.edit().putString("last_mode", mode.name).apply()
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
                CameraMode.CINEMA_LOG -> VideoQualityPreset.QHD_27K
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

            if (nextGrade.preset != s.grade.preset) {
                loadPresetLutAsync(nextGrade.preset)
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
                activeCustomSlot = null,
                activeSceneSuggestion = null,
            )
        }
    }

    /**
     * Quick focal-length pills: 0.6x (15mm UW), 24mm (1x), 28mm (1.17x), 35mm (1.46x), 48mm (2x).
     */
    fun selectFocalLength(mm: Int) {
        val ratio = when (mm) {
            15, 0 -> 0.6f
            24 -> 1.0f
            28 -> 1.17f
            35 -> 1.46f
            48 -> 2.0f
            else -> 1.0f
        }
        selectZoomPreset(ratio)
    }

    /**
     * Smooth 60fps exponential zoom animation (iPhone Cinema Zoom curve — ZERO sudden jumping during video recording!).
     */
    fun animateZoomTo(targetZoom: Float, durationMs: Long = 320L) {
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

    fun selectZoomPreset(targetZoom: Float) {
        val s = _uiState.value
        val lenses = s.lenses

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
                val nextLens = lenses[uwIdx]
                _uiState.update {
                    it.copy(
                        selectedLensIndex = uwIdx,
                        controls = clampManualExposureForLens(it.controls.copy(zoomRatio = 1.0f), nextLens)
                    )
                }
                lastZoomTickRatio = 1.0f
                openActiveLens()
                return
            }
        } else {
            val mainIdx = lenses.indexOfFirst { !it.isFront && it.cameraId == "0" }
            if (mainIdx >= 0 && mainIdx != s.selectedLensIndex && s.activeLens?.isFront != true) {
                zoomAnimJob?.cancel()
                soundEngine.playLensSwitch()
                val nextLens = lenses[mainIdx]
                _uiState.update {
                    it.copy(
                        selectedLensIndex = mainIdx,
                        controls = clampManualExposureForLens(it.controls.copy(zoomRatio = 1.0f), nextLens)
                    )
                }
                lastZoomTickRatio = 1.0f
                openActiveLens()
                if (targetZoom > 1.05f) {
                    animateZoomTo(targetZoom, durationMs = 280L)
                }
                return
            }
        }
        animateZoomTo(targetZoom, durationMs = if (s.isRecording) 420L else 260L)
    }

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
            val nextLens = s.lenses[targetIdx]
            _uiState.update {
                it.copy(
                    selectedLensIndex = targetIdx,
                    controls = clampManualExposureForLens(
                        it.controls.copy(zoomRatio = 1.0f, aeAfLocked = false),
                        nextLens
                    ),
                )
            }
            lastZoomTickRatio = 1.0f
            openActiveLens()
        }
    }

    private fun clampManualExposureForLens(
        controls: ManualCameraControls,
        lens: LensInfo?,
    ): ManualCameraControls {
        if (lens == null) return controls
        val minIso = (lens.isoRange?.lower ?: 50).coerceAtLeast(25)
        val maxIso = (lens.isoRange?.upper ?: 6400).coerceAtLeast(minIso)
        val minExp = (lens.exposureRangeNs?.lower ?: 100_000L).coerceAtLeast(50_000L)
        val maxExp = (lens.exposureRangeNs?.upper ?: 1_000_000_000L).coerceAtLeast(minExp)
        return controls.copy(
            iso = controls.iso.coerceIn(minIso, maxIso),
            shutterSpeedNs = controls.shutterSpeedNs.coerceIn(minExp, maxExp),
        )
    }

    /**
     * Smooth Auto -> Manual Exposure transition: snapshots live measured ISO & Shutter clamped
     * to the active lens hardware range so disabling Auto Exposure never jumps brightness!
     */
    fun setAutoExposure(auto: Boolean) {
        soundEngine.playUiTap()
        val s = _uiState.value
        if (!auto && s.controls.autoExposure) {
            val lens = s.activeLens
            val minIso = (lens?.isoRange?.lower ?: 50).coerceAtLeast(25)
            val maxIso = (lens?.isoRange?.upper ?: 6400).coerceAtLeast(minIso)
            val minExp = (lens?.exposureRangeNs?.lower ?: 100_000L).coerceAtLeast(50_000L)
            val maxExp = (lens?.exposureRangeNs?.upper ?: 1_000_000_000L).coerceAtLeast(minExp)
            val liveIso = if (s.telemetry.iso > 0) s.telemetry.iso.coerceIn(minIso, maxIso)
                else s.controls.iso.coerceIn(minIso, maxIso)
            val liveExp = if (s.telemetry.exposureNs > 0L) s.telemetry.exposureNs.coerceIn(minExp, maxExp)
                else s.controls.shutterSpeedNs.coerceIn(minExp, maxExp)
            updateControls {
                it.copy(
                    autoExposure = false,
                    useShutterAngle = false,
                    iso = liveIso,
                    shutterSpeedNs = liveExp,
                    evCompensation = 0,
                )
            }
            showMinimalCornerStatus("يدوي · ISO $liveIso")
        } else {
            updateControls { it.copy(autoExposure = auto) }
            if (auto) showMinimalCornerStatus("تعريض تلقائي AE")
        }
    }

    fun toggleVideoEis() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.videoEisEnabled
        updateControls { it.copy(videoEisEnabled = next) }
        showMinimalCornerStatus(if (next) "تثبيت EIS (~1.2x) مفعّل" else "تثبيت OIS بصري فقط (بدون قص)")
    }

    // --- Customizable Top Toolbar ---
    fun toggleTopBarTool(tool: TopBarTool) {
        soundEngine.playUiTap()
        _uiState.update { s ->
            val list = s.topBarTools.toMutableList()
            if (tool in list) {
                if (list.size > 2) list.remove(tool)
            } else {
                list.add(tool)
            }
            saveTopBarTools(list)
            s.copy(topBarTools = list)
        }
    }

    fun moveTopBarTool(tool: TopBarTool, delta: Int) {
        soundEngine.playUiTap()
        _uiState.update { s ->
            val list = s.topBarTools.toMutableList()
            val idx = list.indexOf(tool)
            if (idx < 0) return@update s
            val dst = (idx + delta).coerceIn(0, list.lastIndex)
            if (dst == idx) return@update s
            list.removeAt(idx)
            list.add(dst, tool)
            saveTopBarTools(list)
            s.copy(topBarTools = list)
        }
    }

    fun resetTopBarTools() {
        soundEngine.playUiTap()
        saveTopBarTools(TopBarTool.DEFAULT_ORDER)
        _uiState.update { it.copy(topBarTools = TopBarTool.DEFAULT_ORDER) }
    }

    // --- C1 / C2 / C3 Custom Camera Presets ---
    fun applyCustomPreset(slotId: Int) {
        if (_uiState.value.isRecording) return
        val preset = _uiState.value.customPresets.firstOrNull { it.slotId == slotId } ?: return
        soundEngine.playLensSwitch()

        val s = _uiState.value
        val targetLensIdx = if (preset.useUltrawide) {
            s.lenses.indexOfFirst { !it.isFront && it.zoomLabel == "0.6x" }.takeIf { it >= 0 } ?: s.selectedLensIndex
        } else {
            s.lenses.indexOfFirst { !it.isFront && it.cameraId == "0" }.takeIf { it >= 0 } ?: s.selectedLensIndex
        }
        val lensChanged = targetLensIdx != s.selectedLensIndex

        val nextAspect = if (preset.mode.isVideo) AspectRatioMode.RATIO_16_9 else AspectRatioMode.RATIO_4_3
        val isNat = preset.preset == ColorPreset.NATURAL
        val nextGrade = s.grade.copy(
            preset = preset.preset,
            presetIntensity = preset.presetIntensity,
            videoNaturalProfile = preset.videoNaturalProfile,
            vignette = if (isNat) 0f else preset.preset.defaultVignette,
            grain = if (isNat) 0f else preset.preset.defaultGrain,
            halation = if (isNat) 0f else preset.preset.defaultHalation,
        )
        val nextControls = s.controls.copy(
            zoomRatio = if (preset.useUltrawide) 1.0f else preset.zoomRatio,
            evCompensation = preset.evCompensation,
            hdrPlusEnhanced = preset.hdrPlusEnhanced,
            hdrMode = if (preset.hdrPlusEnhanced) HdrMode.HDR_PLUS else HdrMode.HDR,
            rawBurstFrames = preset.rawBurstFrames,
            aeAfLocked = false,
        )

        loadPresetLutAsync(preset.preset)
        glEngine.setVideoMode(preset.mode.isVideo)
        glEngine.updateGradeParams(nextGrade)
        _uiState.update {
            it.copy(
                selectedLensIndex = targetLensIdx,
                mode = preset.mode,
                photoFormat = preset.photoFormat,
                aspectRatio = nextAspect,
                videoQuality = preset.videoQuality,
                videoFps = preset.videoFps,
                grade = nextGrade,
                controls = nextControls,
                activeCustomSlot = slotId,
            )
        }
        if (lensChanged) {
            openActiveLens()
        } else {
            cameraController.updateControls(nextControls)
            cameraController.updateModeOrFormat(
                mode = preset.mode,
                photoFormat = preset.photoFormat,
                videoPipeline = s.videoPipeline,
                videoQuality = preset.videoQuality,
                aspectRatio = nextAspect,
                videoFps = preset.videoFps,
                videoBitrate = s.videoBitrate,
                encoder = s.videoEncoder,
            )
        }
        showMinimalCornerStatus("C$slotId · ${preset.name}")
    }

    fun saveCurrentToCustomPreset(slotId: Int) {
        soundEngine.playFocusLock()
        val s = _uiState.value
        val existing = s.customPresets.firstOrNull { it.slotId == slotId }
        val isUw = s.activeLens?.zoomLabel == "0.6x"
        val focalLabel = when {
            isUw -> "0.6x"
            s.controls.zoomRatio in 1.12f..1.25f -> "28mm"
            s.controls.zoomRatio in 1.38f..1.58f -> "35mm"
            s.controls.zoomRatio >= 1.90f -> "48mm"
            else -> "24mm"
        }
        val autoName = if (s.mode.isVideo) {
            "${s.videoQuality.badge}${s.videoFps.fps} ${s.grade.preset.shortName}"
        } else {
            "$focalLabel ${s.grade.preset.shortName}"
        }
        val updatedPreset = CustomCameraPreset(
            slotId = slotId,
            name = autoName.ifBlank { existing?.name ?: "C$slotId" },
            mode = s.mode,
            photoFormat = s.photoFormat,
            zoomRatio = s.controls.zoomRatio,
            useUltrawide = isUw,
            preset = s.grade.preset,
            presetIntensity = s.grade.presetIntensity,
            videoNaturalProfile = s.grade.videoNaturalProfile,
            evCompensation = s.controls.evCompensation,
            hdrPlusEnhanced = s.controls.hdrPlusEnhanced,
            rawBurstFrames = s.controls.rawBurstFrames,
            videoQuality = s.videoQuality,
            videoFps = s.videoFps,
        )
        val nextList = s.customPresets.map { if (it.slotId == slotId) updatedPreset else it }
        saveCustomPresets(nextList)
        _uiState.update { it.copy(customPresets = nextList, activeCustomSlot = slotId) }
        showMinimalCornerStatus("تم حفظ C$slotId (${updatedPreset.name}) ✓")
    }

    // --- Preserve Settings ---
    fun updatePreserveConfig(transform: (PreserveSettingsConfig) -> PreserveSettingsConfig) {
        soundEngine.playUiTap()
        _uiState.update { s ->
            val p = transform(s.preserveConfig)
            prefs.edit()
                .putBoolean("preserve_mode", p.preserveMode)
                .putBoolean("preserve_exposure", p.preserveExposure)
                .putBoolean("preserve_style_lut", p.preserveStyleAndLut)
                .putBoolean("preserve_pro_controls", p.preserveProControls)
                .putBoolean("preserve_video_natural", p.preserveVideoNatural)
                .apply()
            s.copy(preserveConfig = p)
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

    fun toggleLogRec709Preview() {
        soundEngine.playUiTap()
        val next = !_uiState.value.grade.logRec709Preview
        updateGrade { it.copy(logRec709Preview = next) }
        showMinimalCornerStatus(if (next) "معاينة Rec.709 (تسجيل Log خام)" else "معاينة Log خام")
    }

    fun toggleAudioWindFilter() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.audioWindFilterEnabled
        audioMonitor.windFilterEnabled = next
        updateControls { it.copy(audioWindFilterEnabled = next) }
        showMinimalCornerStatus(if (next) "فلتر الرياح HPF 120Hz مفعّل" else "إيقاف فلتر الرياح HPF")
    }

    fun setVideoQuality(q: VideoQualityPreset) {
        if (_uiState.value.isRecording) return
        _uiState.update { s ->
            // Verified rodin HAL limit: no 4K/2.7K @ 120fps -> step down to 60fps if user picks 4K/2.7K while at 120fps
            val safeFps = if (s.videoFps == VideoFps.FPS_120 && (q == VideoQualityPreset.UHD_4K || q == VideoQualityPreset.QHD_27K)) {
                VideoFps.FPS_60
            } else s.videoFps
            cameraController.updateModeOrFormat(s.mode, s.photoFormat, s.videoPipeline, q, s.aspectRatio, safeFps, s.videoBitrate, s.videoEncoder)
            s.copy(videoQuality = q, videoFps = safeFps)
        }
    }

    fun setVideoFps(fps: VideoFps) {
        if (_uiState.value.isRecording) return
        val isUw = _uiState.value.activeLens?.zoomLabel == "0.6x"
        val effectiveFps = if (isUw && fps.fps > 30) VideoFps.FPS_30 else fps
        _uiState.update { s ->
            val safeQuality = if (effectiveFps == VideoFps.FPS_120 &&
                (s.videoQuality == VideoQualityPreset.UHD_4K || s.videoQuality == VideoQualityPreset.QHD_27K)
            ) {
                VideoQualityPreset.FHD_1080
            } else s.videoQuality
            cameraController.updateModeOrFormat(s.mode, s.photoFormat, s.videoPipeline, safeQuality, s.aspectRatio, effectiveFps, s.videoBitrate, s.videoEncoder)
            s.copy(videoQuality = safeQuality, videoFps = effectiveFps)
        }
        if (isUw && fps.fps > 30) {
            showMinimalCornerStatus("الواسعة 0.6x تدعم حتى 30fps فقط")
        } else if (effectiveFps == VideoFps.FPS_120) {
            showMinimalCornerStatus("1080p·120fps (الحد المدعوم على rodin)")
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

    private fun loadPresetLutAsync(preset: ColorPreset) {
        if (preset.assetLutPath == null) {
            glEngine.loadPresetLut(null)
            viewModelScope.launch(Dispatchers.IO) {
                NativeRawPipeline.setVulkanPresetLut3D(null)
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val lut = BuiltInLutRegistry.loadForPreset(getApplication(), preset)
            glEngine.loadPresetLut(lut)
            NativeRawPipeline.setVulkanPresetLut3D(lut)
        }
    }

    fun selectColorPreset(preset: ColorPreset) {
        soundEngine.playUiTap()
        loadPresetLutAsync(preset)
        val isNat = preset == ColorPreset.NATURAL
        updateGrade { g ->
            g.copy(
                preset = preset,
                presetIntensity = if (isNat) 0.90f else 0.92f,
                vignette = if (isNat) 0f else preset.defaultVignette,
                grain = if (isNat) 0f else preset.defaultGrain,
                halation = if (isNat) 0f else preset.defaultHalation,
            )
        }
    }

    fun selectPhotographicStylePalette(palette: PhotographicStylePalette) {
        soundEngine.playUiTap()
        updateGrade { g ->
            g.copy(
                stylePalette = palette,
                styleTone = palette.tone,
                styleColor = palette.color,
                warmth = palette.warmth,
            )
        }
    }

    fun setStyleToneColor(tone: Float, color: Float) {
        updateGrade { g ->
            g.copy(
                styleTone = tone.coerceIn(-1f, 1f),
                styleColor = color.coerceIn(-1f, 1f),
            )
        }
    }

    fun resetPhotographicStyle() {
        soundEngine.playUiTap()
        updateGrade { g ->
            g.copy(
                stylePalette = PhotographicStylePalette.STANDARD,
                styleTone = 0f,
                styleColor = 0f,
                warmth = 0f,
            )
        }
    }

    fun updateGrade(transform: (ColorGradeParams) -> ColorGradeParams) {
        _uiState.update { s ->
            val updated = transform(s.grade)
            if (updated.videoNaturalProfile != s.grade.videoNaturalProfile) {
                prefs.edit().putBoolean("video_natural_profile", updated.videoNaturalProfile).apply()
            }
            if (updated.preset != s.grade.preset) {
                prefs.edit().putString("last_preset", updated.preset.name).apply()
            }
            glEngine.updateGradeParams(updated)
            s.copy(grade = updated)
        }
    }

    fun selectVideoColorProfile(preset: ColorPreset, naturalNeutral: Boolean) {
        soundEngine.playUiTap()
        loadPresetLutAsync(preset)
        val isNat = preset == ColorPreset.NATURAL
        updateGrade { g ->
            g.copy(
                preset = preset,
                videoNaturalProfile = if (isNat) naturalNeutral else g.videoNaturalProfile,
                presetIntensity = if (isNat) g.presetIntensity else 0.92f,
                vignette = if (isNat) 0f else preset.defaultVignette,
                grain = if (isNat) 0f else preset.defaultGrain,
                halation = if (isNat) 0f else preset.defaultHalation,
            )
        }
    }

    fun toggleVideoNaturalProfile() {
        soundEngine.playUiTap()
        val cur = _uiState.value.grade
        if (cur.preset != ColorPreset.NATURAL) {
            loadPresetLutAsync(ColorPreset.NATURAL)
            updateGrade { g ->
                g.copy(
                    preset = ColorPreset.NATURAL,
                    videoNaturalProfile = true,
                    vignette = 0f,
                    grain = 0f,
                    halation = 0f,
                )
            }
        } else {
            updateGrade { g -> g.copy(videoNaturalProfile = !g.videoNaturalProfile) }
        }
    }

    fun resetGradeAdjustments() {
        loadPresetLutAsync(ColorPreset.NATURAL)
        updateGrade {
            it.copy(
                preset = ColorPreset.NATURAL,
                stylePalette = PhotographicStylePalette.STANDARD,
                styleTone = 0f,
                styleColor = 0f,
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
                halation = 0f,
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
                showMinimalCornerStatus("3D LUT: ${lut.name} ✓")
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

            val ed = prefs.edit()
            var dirty = false
            if (updated.rawBurstFrames != s.controls.rawBurstFrames) { ed.putInt("raw_burst_frames", updated.rawBurstFrames); dirty = true }
            if (updated.cameraSoundsEnabled != s.controls.cameraSoundsEnabled) {
                ed.putBoolean("camera_sounds_enabled", updated.cameraSoundsEnabled)
                soundEngine.enabled = updated.cameraSoundsEnabled
                dirty = true
            }
            if (updated.hdrMode != s.controls.hdrMode) { ed.putString("hdr_mode", updated.hdrMode.name); dirty = true }
            if (updated.hdrPlusEnhanced != s.controls.hdrPlusEnhanced) { ed.putBoolean("hdr_plus_enhanced", updated.hdrPlusEnhanced); dirty = true }
            if (updated.gridStyle != s.controls.gridStyle) { ed.putString("grid_style", updated.gridStyle.name); dirty = true }
            if (updated.antibanding != s.controls.antibanding) { ed.putString("antibanding", updated.antibanding.name); dirty = true }
            if (updated.volumeKeyAction != s.controls.volumeKeyAction) { ed.putString("volume_key_action", updated.volumeKeyAction.name); dirty = true }
            if (updated.viewOutsideFrame != s.controls.viewOutsideFrame) { ed.putBoolean("view_outside_frame", updated.viewOutsideFrame); dirty = true }
            if (updated.showDebugTelemetry != s.controls.showDebugTelemetry) { ed.putBoolean("show_debug_telemetry", updated.showDebugTelemetry); dirty = true }
            if (updated.zslPreBufferEnabled != s.controls.zslPreBufferEnabled) { ed.putBoolean("zsl_prebuffer", updated.zslPreBufferEnabled); dirty = true }
            if (updated.ultraHdrEnabled != s.controls.ultraHdrEnabled) { ed.putBoolean("ultra_hdr_enabled", updated.ultraHdrEnabled); dirty = true }
            if (updated.mergedMultiFrameDng != s.controls.mergedMultiFrameDng) { ed.putBoolean("merged_multi_frame_dng", updated.mergedMultiFrameDng); dirty = true }
            if (updated.faceAwareMetering != s.controls.faceAwareMetering) { ed.putBoolean("face_aware_metering", updated.faceAwareMetering); dirty = true }
            if (updated.nightModeSetting != s.controls.nightModeSetting) { ed.putString("night_mode_setting", updated.nightModeSetting.name); dirty = true }
            if (updated.longExposureDuration != s.controls.longExposureDuration) { ed.putString("long_exp_duration", updated.longExposureDuration.name); dirty = true }
            if (updated.motionPhotoEnabled != s.controls.motionPhotoEnabled) { ed.putBoolean("motion_photo_enabled", updated.motionPhotoEnabled); dirty = true }
            if (updated.cameraFrameEnabled != s.controls.cameraFrameEnabled) { ed.putBoolean("camera_frame_enabled", updated.cameraFrameEnabled); dirty = true }
            if (updated.cameraFrameSignature != s.controls.cameraFrameSignature) { ed.putString("camera_frame_signature", updated.cameraFrameSignature); dirty = true }
            if (updated.aiSceneAdvisorEnabled != s.controls.aiSceneAdvisorEnabled) {
                ed.putBoolean("ai_scene_advisor_enabled", updated.aiSceneAdvisorEnabled)
                glEngine.setSceneFrameMetricsListener(updated.aiSceneAdvisorEnabled) { m -> aiSceneAdvisor.updateFrameMetrics(m) }
                if (!updated.aiSceneAdvisorEnabled) aiSceneAdvisor.reset()
                dirty = true
            }
            if (updated.lightFastUiEnabled != s.controls.lightFastUiEnabled) { ed.putBoolean("light_fast_ui_enabled", updated.lightFastUiEnabled); dirty = true }
            if (updated.evCompensation != s.controls.evCompensation) { ed.putInt("last_ev", updated.evCompensation); dirty = true }
            if (updated.autoExposure != s.controls.autoExposure) { ed.putBoolean("last_auto_exp", updated.autoExposure); dirty = true }
            if (updated.iso != s.controls.iso) { ed.putInt("last_iso", updated.iso); dirty = true }
            if (updated.wbAuto != s.controls.wbAuto) { ed.putBoolean("last_wb_auto", updated.wbAuto); dirty = true }
            if (updated.wbKelvin != s.controls.wbKelvin) { ed.putInt("last_wb_kelvin", updated.wbKelvin); dirty = true }
            if (updated.wbTint != s.controls.wbTint) { ed.putFloat("last_wb_tint", updated.wbTint); dirty = true }
            if (dirty) ed.apply()

            glEngine.setHistogramEnabled(updated.showHistogram)
            cameraController.updateControls(updated)
            s.copy(
                controls = updated,
                activeSceneSuggestion = if (updated.aiSceneAdvisorEnabled) s.activeSceneSuggestion else null,
            )
        }
    }

    fun playUiTap() {
        soundEngine.playUiTap()
    }

    fun playDialDetent() {
        soundEngine.playDialDetent()
    }

    fun setHdrMode(mode: HdrMode) {
        soundEngine.playUiTap()
        val enhanced = mode == HdrMode.HDR_PLUS || mode == HdrMode.HDR_PLUS_ENHANCED
        updateControls { it.copy(hdrMode = mode, hdrPlusEnhanced = enhanced) }
        showMinimalCornerStatus(mode.badge)
    }

    fun toggleHdrPlus() {
        val entries = HdrMode.entries
        val next = entries[(entries.indexOf(_uiState.value.controls.hdrMode) + 1) % entries.size]
        setHdrMode(next)
    }

    fun setNightModeSetting(setting: NightModeSetting) {
        soundEngine.playUiTap()
        updateControls { it.copy(nightModeSetting = setting) }
        showMinimalCornerStatus("الليلي: ${setting.labelAr}")
    }

    fun cycleNightModeSetting() {
        val entries = NightModeSetting.entries
        val next = entries[(entries.indexOf(_uiState.value.controls.nightModeSetting) + 1) % entries.size]
        setNightModeSetting(next)
    }

    fun setLongExposureDuration(duration: LongExposureDuration) {
        soundEngine.playUiTap()
        updateControls { it.copy(longExposureDuration = duration) }
        showMinimalCornerStatus("تعريض طويل: ${duration.label}")
    }

    fun toggleUltraHdr() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.ultraHdrEnabled
        updateControls { it.copy(ultraHdrEnabled = next) }
        showMinimalCornerStatus(if (next) "Ultra HDR (JPEG_R) مفعّل" else "SDR قياسي")
    }

    fun toggleMergedMultiFrameDng() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.mergedMultiFrameDng
        updateControls { it.copy(mergedMultiFrameDng = next) }
    }

    fun toggleFaceAwareMetering() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.faceAwareMetering
        updateControls { it.copy(faceAwareMetering = next) }
    }

    fun toggleMotionPhoto() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.motionPhotoEnabled
        updateControls { it.copy(motionPhotoEnabled = next) }
        showMinimalCornerStatus(if (next) "صورة متحركة مفعّلة" else "إيقاف الصورة المتحركة")
    }

    fun toggleCameraFrame() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.cameraFrameEnabled
        updateControls { it.copy(cameraFrameEnabled = next) }
    }

    fun setCameraFrameSignature(sig: String) {
        updateControls { it.copy(cameraFrameSignature = sig.take(40)) }
    }

    fun toggleAiSceneAdvisor() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.aiSceneAdvisorEnabled
        updateControls { it.copy(aiSceneAdvisorEnabled = next) }
    }

    fun toggleLightFastUi() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.lightFastUiEnabled
        updateControls { it.copy(lightFastUiEnabled = next) }
        showMinimalCornerStatus(if (next) "واجهة Pro السريعة مفعّلة" else "واجهة Liquid Glass القياسية")
    }

    fun startQuickBurst() {
        if (_uiState.value.mode.isVideo) return
        soundEngine.playUiTap()
        cameraController.startQuickBurst()
        showMinimalCornerStatus("تتابع سريع ZSL…")
    }

    fun stopQuickBurst() {
        cameraController.stopQuickBurst()
    }

    fun dismissSceneSuggestion() {
        val cur = _uiState.value.activeSceneSuggestion ?: return
        soundEngine.playUiTap()
        aiSceneAdvisor.dismiss(cur.type)
        _uiState.update { it.copy(activeSceneSuggestion = null) }
    }

    fun applySceneSuggestion() {
        val suggestion = _uiState.value.activeSceneSuggestion ?: return
        soundEngine.playFocusLock()
        aiSceneAdvisor.markApplied(suggestion.type)
        _uiState.update { it.copy(activeSceneSuggestion = null) }

        when (suggestion.type) {
            SceneSuggestionType.PERSON_PORTRAIT -> {
                selectMode(CameraMode.PORTRAIT)
                updateControls { it.copy(faceAwareMetering = true) }
                updateGrade { it.copy(skinToneGuard = true) }
                showMinimalCornerStatus("وضع البورتريه الأصلي وحماية البشرة ✓")
            }
            SceneSuggestionType.ULTRAWIDE -> {
                selectZoomPreset(0.6f)
                updateControls { it.copy(ultraWideLdcEnabled = true) }
                showMinimalCornerStatus("العدسة الواسعة 0.6x مع تصحيح LDC ✓")
            }
            SceneSuggestionType.MOON -> {
                setHdrMode(HdrMode.HDR_PLUS)
                updateControls { it.copy(autoExposure = true, evCompensation = -10) }
                animateZoomTo(4.0f, 340L)
                showMinimalCornerStatus("وصفة القمر (EV -2.5 · 4x) ✓")
            }
            SceneSuggestionType.FOOD -> {
                updateGrade { it.copy(styleTone = 0.08f, styleColor = 0.24f, warmth = 0.16f, vibrance = 0.12f) }
                showMinimalCornerStatus("ألوان الطعام الدافئة ✓")
            }
            SceneSuggestionType.FOLIAGE -> {
                setHdrMode(HdrMode.HDR_PLUS)
                updateGrade { it.copy(styleTone = -0.06f, styleColor = 0.14f, contrast = 0.08f) }
                showMinimalCornerStatus("توازن الطبيعة والأشجار ✓")
            }
            SceneSuggestionType.WATER -> {
                selectMode(CameraMode.LONG_EXPOSURE)
                setLongExposureDuration(LongExposureDuration.S2)
                showMinimalCornerStatus("تعريض طويل 2s لتنعيم المياه ✓")
            }
            SceneSuggestionType.LANDSCAPE -> {
                setHdrMode(HdrMode.HDR_PLUS_ENHANCED)
                updateGrade { it.copy(contrast = 0.08f, vibrance = 0.10f) }
                showMinimalCornerStatus("HDR++ للمناظر وحماية السماء ✓")
            }
            SceneSuggestionType.NIGHT -> {
                selectMode(CameraMode.NIGHT_MFNR)
                setNightModeSetting(NightModeSetting.MAX)
                showMinimalCornerStatus("الوضع الليلي الأقصى ✓")
            }
            SceneSuggestionType.DOCUMENT -> {
                setHdrMode(HdrMode.OFF)
                selectColorPreset(ColorPreset.NATURAL)
                updateControls { it.copy(wbAuto = true) }
                updateGrade { it.copy(contrast = 0.14f) }
                showMinimalCornerStatus("وصفة المستندات النقية ✓")
            }
            SceneSuggestionType.FIREWORKS -> {
                selectMode(CameraMode.LONG_EXPOSURE)
                setLongExposureDuration(LongExposureDuration.S1)
                showMinimalCornerStatus("تعريض 1s للألعاب النارية ✓")
            }
            SceneSuggestionType.BACKLIT -> {
                setHdrMode(HdrMode.HDR_PLUS_ENHANCED)
                updateControls { it.copy(faceAwareMetering = true) }
                updateGrade { it.copy(skinToneGuard = true) }
                showMinimalCornerStatus("HDR++ وحماية الوجه من الإضاءة الخلفية ✓")
            }
        }
    }

    // --- Phase 5C: 100% Built-in rodin Native Features Controls ---
    fun setPortraitEngine(engine: PortraitEngineMode) {
        soundEngine.playUiTap()
        updateControls { it.copy(portraitEngine = engine) }
        showMinimalCornerStatus("بورتريه: ${engine.badge}")
    }

    fun setPortraitAperture(apertureF: Float) {
        val clamped = apertureF.coerceIn(1.0f, 16.0f)
        if (abs(clamped - _uiState.value.controls.portraitApertureF) >= 0.4f) {
            soundEngine.playDialDetent()
        }
        updateControls { it.copy(portraitApertureF = clamped) }
    }

    fun setPortraitBokehShape(shape: PortraitBokehShape) {
        soundEngine.playUiTap()
        updateControls { it.copy(portraitBokehShape = shape) }
        showMinimalCornerStatus("شكل البوكيه: ${shape.labelAr}")
    }

    fun setPortraitBokehBrightness(brightness: Int) {
        updateControls { it.copy(portraitBokehBrightness = brightness.coerceIn(0, 100)) }
    }

    fun setPortraitLighting(lighting: PortraitLightingMode) {
        soundEngine.playUiTap()
        updateControls { it.copy(portraitLighting = lighting) }
        showMinimalCornerStatus("إضاءة البورتريه: ${lighting.labelAr}")
    }

    fun toggleVideoBokeh() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.videoBokehEnabled
        updateControls { it.copy(videoBokehEnabled = next) }
        showMinimalCornerStatus(if (next) "عزل الفيديو الأصلي (ID=4 VSDOF) مفعّل" else "إيقاف عزل الفيديو")
    }

    fun toggleObjectTracking() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.objectTrackingEnabled
        updateControls { it.copy(objectTrackingEnabled = next) }
        showMinimalCornerStatus(if (next) "تتبع الأجسام APU مفعّل — المس هدفاً" else "إيقاف تتبع الأجسام")
    }

    fun toggleEyeTracking() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.eyeTrackingEnabled
        updateControls { it.copy(eyeTrackingEnabled = next) }
        showMinimalCornerStatus(if (next) "تتبع العين APU مفعّل" else "إيقاف تتبع العين")
    }

    fun setSkinSmoothLevel(level: Int) {
        val clamped = level.coerceIn(0, 100)
        if (abs(clamped - _uiState.value.controls.skinSmoothLevel) >= 10) {
            soundEngine.playDialDetent()
        }
        updateControls { it.copy(skinSmoothLevel = clamped) }
    }

    fun toggleVideoAinr() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.videoAinrEnabled
        updateControls { it.copy(videoAinrEnabled = next) }
        showMinimalCornerStatus(if (next) "Video AINR (MTK) مفعّل" else "إيقاف Video AINR")
    }

    fun toggleUltraWideLdc() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.ultraWideLdcEnabled
        updateControls { it.copy(ultraWideLdcEnabled = next) }
        showMinimalCornerStatus(if (next) "تصحيح تشوه الواسعة LDC مفعّل" else "إيقاف تصحيح الواسعة")
    }

    fun toggleNativeSdkUnlockFlags() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.nativeSdkUnlockFlags
        updateControls { it.copy(nativeSdkUnlockFlags = next) }
        showMinimalCornerStatus(if (next) "تفعيل أعلام Xiaomi SDK / MIVI2" else "إيقاف أعلام SDK / MIVI2")
    }

    fun dismissLensDirtyWarning() {
        soundEngine.playUiTap()
        _uiState.update { it.copy(lensDirtyDismissedUntilMs = System.currentTimeMillis() + 60_000L) }
    }

    fun toggleZslPreBuffer() {
        soundEngine.playUiTap()
        val next = !_uiState.value.controls.zslPreBufferEnabled
        updateControls { it.copy(zslPreBufferEnabled = next) }
        showMinimalCornerStatus(if (next) "ZSL استباقي 20fps مفعّل" else "معاينة 60fps قياسية")
    }

    fun setGridStyle(style: GridStyle) {
        soundEngine.playUiTap()
        updateControls { it.copy(gridStyle = style, showGrid = style != GridStyle.OFF) }
    }

    fun cycleGridStyle() {
        val entries = GridStyle.entries
        val next = entries[(entries.indexOf(_uiState.value.controls.gridStyle) + 1) % entries.size]
        setGridStyle(next)
    }

    fun setAntibanding(mode: AntibandingMode) {
        soundEngine.playUiTap()
        updateControls { it.copy(antibanding = mode) }
    }

    fun setVolumeKeyAction(action: VolumeKeyAction) {
        soundEngine.playUiTap()
        updateControls { it.copy(volumeKeyAction = action) }
    }

    fun toggleFocusMode() {
        val nextAuto = !_uiState.value.controls.autoFocus
        val maxF = (_uiState.value.activeLens?.minFocusDistance ?: 10f).coerceAtLeast(1f)
        val curDist = _uiState.value.controls.focusDistance.coerceIn(0f, maxF)
        soundEngine.playFocusDepthTick(if (nextAuto) 0.1f else (curDist / maxF))
        if (nextAuto) {
            setManualFocusLoupeActive(false)
        }
        updateControls { it.copy(autoFocus = nextAuto, aeAfLocked = false) }
    }

    fun setManualFocusDistance(dist: Float) {
        val maxF = (_uiState.value.activeLens?.minFocusDistance ?: 10f).coerceAtLeast(1f)
        val clamped = dist.coerceIn(0f, maxF)
        if (abs(clamped - lastFocusTickDist) >= maxF * 0.03f) {
            lastFocusTickDist = clamped
            soundEngine.playFocusDepthTick(clamped / maxF)
        }
        updateControls { it.copy(autoFocus = false, focusDistance = clamped, aeAfLocked = false) }
    }

    fun setManualFocusLoupeActive(active: Boolean) {
        val prefZoom = _uiState.value.mfLoupePreferredZoom
        glEngine.setManualFocusLoupe(if (active) prefZoom else 1.0f)
        _uiState.update { it.copy(mfLoupeActive = active) }
    }

    fun toggleMfLoupePreferredZoom() {
        soundEngine.playUiTap()
        _uiState.update { s ->
            val next = if (s.mfLoupePreferredZoom < 3.0f) 4.0f else 2.0f
            if (s.mfLoupeActive) glEngine.setManualFocusLoupe(next)
            s.copy(mfLoupePreferredZoom = next)
        }
    }

    fun toggleAwb() {
        soundEngine.playUiTap()
        val currentlyAuto = _uiState.value.controls.wbAuto
        if (currentlyAuto) {
            // Snap Kelvin dial to live measured CCT before locking Manual WB -> ZERO green screen & ZERO color jump!
            val liveK = cameraController.currentLiveCctKelvin()
            updateControls { it.copy(wbAuto = false, wbKelvin = liveK, wbTint = 0f) }
            showMinimalCornerStatus("WB يدوي · ${liveK}K")
        } else {
            updateControls { it.copy(wbAuto = true) }
            showMinimalCornerStatus("AWB تلقائي")
        }
    }

    fun setWbKelvin(kelvin: Int) {
        val clamped = kelvin.coerceIn(2500, 8500)
        if (abs(clamped - _uiState.value.controls.wbKelvin) >= 120) {
            soundEngine.playDialDetent()
        }
        updateControls { it.copy(wbAuto = false, wbKelvin = clamped) }
    }

    fun setWbTint(tint: Float) {
        val clamped = tint.coerceIn(-1f, 1f)
        if (abs(clamped - _uiState.value.controls.wbTint) >= 0.08f) {
            soundEngine.playDialDetent()
        }
        updateControls { it.copy(wbAuto = false, wbTint = clamped) }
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
        if (!_uiState.value.controls.autoFocus || _uiState.value.controls.aeAfLocked) {
            updateControls { it.copy(autoFocus = true, aeAfLocked = false) }
        }
        setManualFocusLoupeActive(false)
        soundEngine.playFocusLock()
        cameraController.tapToFocus(normX, normY)
    }

    fun setIndependentMeteringPoint(normX: Float, normY: Float) {
        soundEngine.playDialDetent()
        cameraController.setIndependentMeteringPoint(normX, normY)
    }

    fun setAeAfLock(locked: Boolean, normX: Float? = null, normY: Float? = null) {
        soundEngine.playFocusLock()
        updateControls { it.copy(autoFocus = true, aeAfLocked = locked) }
        cameraController.setAeAfLock(locked, normX, normY)
        showMinimalCornerStatus(if (locked) "AE/AF LOCK" else "AE/AF تلقائي")
    }

    fun clearFocusMetering() {
        updateControls { it.copy(aeAfLocked = false) }
        cameraController.clearFocusMetering()
    }

    fun handleVolumeKey(isVolumeUp: Boolean): Boolean {
        val action = _uiState.value.controls.volumeKeyAction
        return when (action) {
            VolumeKeyAction.SHUTTER, VolumeKeyAction.BURST -> {
                onShutterClick()
                true
            }
            VolumeKeyAction.ZOOM -> {
                val cur = _uiState.value.controls.zoomRatio
                val step = if (isVolumeUp) 1.25f else 0.8f
                setZoomContinuous(cur * step)
                true
            }
            VolumeKeyAction.EV -> {
                val delta = if (isVolumeUp) 1 else -1
                soundEngine.playDialDetent()
                updateControls { it.copy(autoExposure = true, evCompensation = (it.evCompensation + delta).coerceIn(-12, 12)) }
                true
            }
        }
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
                cm?.setPrimaryClip(ClipData.newPlainText("LumaPro Phase 5C Native rodin HAL Report", text))
            }
            _uiState.update {
                it.copy(
                    halSummary = halReport.compactBadgeSummary(),
                    nativeVulkanSummary = vkSummary,
                    vulkanEngineSummary = vkEngine,
                    toastMessage = "تم نسخ تقرير Phase 5C Native rodin + Vulkan (${text.length} حرف) ✓"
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
                            telemetry = if (recDb != null) s.telemetry.copy(
                                audioDbLevel = recDb,
                                audioDbLeft = recDb,
                                audioDbRight = (recDb - 0.8f).coerceIn(-60f, 0f),
                            ) else s.telemetry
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
        cornerPillJob?.cancel()
        soundEngine.release()
        audioMonitor.stopSync()
        horizonSensor.stop()
        cameraController.releaseAll()
        glEngine.stop()
    }
}
