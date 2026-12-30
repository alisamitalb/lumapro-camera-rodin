package com.lumapro.camera.camera

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import androidx.annotation.RequiresApi
import com.lumapro.camera.model.LensInfo
import org.json.JSONArray
import org.json.JSONObject

data class FormatStreamSpec(
    val formatName: String,
    val formatCode: Int,
    val sizes: List<Size>,
    val maxSizeMinFrameDurationMs: Double?,
    val maxSizeStallDurationMs: Double?,
)

data class ExtensionProbeResult(
    val extensionId: Int,
    val name: String,
    val jpegSizes: List<Size>,
    val yuvSizes: List<Size>,
    val postviewAvailable: Boolean,
    val captureProgressAvailable: Boolean,
    val requestKeyNames: List<String>,
)

data class VendorTagInventory(
    val requestKeys: List<String>,
    val resultKeys: List<String>,
    val sessionKeys: List<String>,
    val physicalRequestKeys: List<String>,
    val characteristicsKeys: List<String>,
) {
    val allUniqueVendorKeys: List<String> by lazy {
        (requestKeys + resultKeys + sessionKeys + physicalRequestKeys + characteristicsKeys)
            .distinct()
            .sorted()
    }

    val mediatekKeys: List<String> by lazy { allUniqueVendorKeys.filter { it.startsWith("com.mediatek.", ignoreCase = true) } }
    val xiaomiKeys: List<String> by lazy { allUniqueVendorKeys.filter { it.startsWith("xiaomi.", ignoreCase = true) || it.startsWith("com.xiaomi.", ignoreCase = true) || it.startsWith("org.quic.", ignoreCase = true) } }
    val qcomKeys: List<String> by lazy { allUniqueVendorKeys.filter { it.startsWith("org.codeaurora.", ignoreCase = true) } }
    val otherVendorKeys: List<String> by lazy {
        val known = (mediatekKeys + xiaomiKeys + qcomKeys).toSet()
        allUniqueVendorKeys.filterNot { it in known }
    }
}

data class CameraHalCapabilities(
    val cameraId: String,
    val facing: String,
    val hardwareLevel: String,
    val focalLengthMm: Float,
    val aperture: Float,
    val sensorPixelArray: Size,
    val cfaPatternName: String,
    val whiteLevel: Int,
    val timestampSource: String,
    val capabilityNames: List<String>,
    val rawSensor: FormatStreamSpec,
    val raw10: FormatStreamSpec,
    val raw12: FormatStreamSpec,
    val rawPrivate: FormatStreamSpec,
    val maxResRawSensorSizes: List<Size>,
    val maxResRaw10Sizes: List<Size>,
    val supportsPrivateReprocessing: Boolean,
    val supportsYuvReprocessing: Boolean,
    val supportsBurstCapture: Boolean,
    val supportsReadSensorSettings: Boolean,
    val supportsUltraHighRes: Boolean,
    val supportsLogicalMultiCamera: Boolean,
    val physicalCameraIds: List<String>,
    val maxNumInputStreams: Int,
    val maxNumOutputRaw: Int,
    val maxNumOutputProc: Int,
    val maxNumOutputProcStalling: Int,
    val pipelineMaxDepth: Int,
    val inputFormats: List<String>,
    val reprocessPairs: Map<String, List<String>>,
    val oisModes: List<String>,
    val oisDataModes: List<String>,
    val dynamicRangeProfiles: List<String> = emptyList(),
    val highSpeedVideoSpecs: List<String> = emptyList(),
    val faceDetectModes: List<String> = emptyList(),
    val antibandingModes: List<String> = emptyList(),
    val vendorCharacteristicsValues: Map<String, String> = emptyMap(),
    val extensions: List<ExtensionProbeResult>,
    val extensionProbeNote: String,
    val vendorTags: VendorTagInventory,
)

data class VulkanSystemCapabilities(
    val hasVulkanLevel: Boolean,
    val vulkanHardwareLevel: Int,
    val vulkanVersionDecoded: String,
    val vulkanVersionRaw: Int,
    val vulkanComputeLevel: Int,
    val vulkanDeqpLevel: Int,
    val supportedAbis: List<String>,
    val totalRamGb: Double,
    val appLargeHeapMb: Int,
)

data class DeviceHalReport(
    val manufacturer: String,
    val model: String,
    val device: String,
    val androidRelease: String,
    val sdkInt: Int,
    val activeStillBackend: String,
    val vulkan: VulkanSystemCapabilities,
    val concurrentCameraSets: List<List<String>> = emptyList(),
    val liveResultTagSnapshot: Map<String, String> = emptyMap(),
    val cameras: List<CameraHalCapabilities>,
) {
    val primaryCamera: CameraHalCapabilities?
        get() = cameras.firstOrNull { it.facing == "BACK" } ?: cameras.firstOrNull()

    fun compactBadgeSummary(): String {
        val cam = primaryCamera
        val raw10Tag = if (cam != null && cam.raw10.sizes.isNotEmpty()) {
            val s = cam.raw10.sizes.first()
            "RAW10 ${s.width}×${s.height}"
        } else "RAW10 N/A"
        val reprocess = buildList {
            if (cam?.supportsPrivateReprocessing == true) add("PRIV")
            if (cam?.supportsYuvReprocessing == true) add("YUV")
        }.ifEmpty { listOf("NONE") }.joinToString("+")
        val extCount = cam?.extensions?.size ?: 0
        val vendorCount = cam?.vendorTags?.allUniqueVendorKeys?.size ?: 0
        return "VK ${vulkan.vulkanVersionDecoded} · $raw10Tag · Reproc:$reprocess · Ext:$extCount · VTags:$vendorCount"
    }
}

object SensorInspector {

    fun inspectAllLenses(context: Context): List<LensInfo> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val result = ArrayList<LensInfo>()

        for (id in manager.cameraIdList) {
            try {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
                val isFront = facing == CameraCharacteristics.LENS_FACING_FRONT

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
                val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty()
                val videoSizes = map.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()

                val maxJpeg = jpegSizes.maxByOrNull { it.width.toLong() * it.height } ?: Size(4000, 3000)
                val maxRaw = rawSizes.maxByOrNull { it.width.toLong() * it.height }
                val maxVideo = videoSizes.maxByOrNull { it.width.toLong() * it.height } ?: Size(3840, 2160)

                val maxResMap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                } else null
                val maxUltraHd = maxResMap?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }

                val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: maxJpeg
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
                val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) && maxRaw != null
                val supportsUltraHd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR) ||
                        (maxUltraHd != null && maxUltraHd.width.toLong() * maxUltraHd.height > maxJpeg.width.toLong() * maxJpeg.height)
                } else false

                val supports10Bit = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                        ?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true
                } else false

                val supportsOis = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.7f
                val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.5f
                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(50, 6400)
                val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                    ?: Range(100_000L, 1_000_000_000L)
                val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 8f

                val hwLevel = hwLevelName(chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))

                val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
                val supports4k60 = videoSizes.any { it.width >= 3840 && it.height >= 2160 } && fpsRanges.any { it.upper >= 60 }

                val mp = ((maxUltraHd ?: maxJpeg).let { it.width.toDouble() * it.height } / 1_000_000.0)
                val (labelAr, badge) = when {
                    isFront -> "أمامية (${"%.0f".format(mp)}MP)" to "FRONT"
                    focal < 2.6f -> "واسعة (${"%.0f".format(mp)}MP)" to "0.6x"
                    focal > 7.5f -> "تقريب (${"%.0f".format(mp)}MP)" to "3x"
                    id == "0" -> "أساسية IMX882 (${"%.0f".format(mp)}MP)" to "1x"
                    else -> "عدسة #$id (${"%.0f".format(mp)}MP)" to "#$id"
                }

                result.add(
                    LensInfo(
                        cameraId = id,
                        labelAr = labelAr,
                        zoomLabel = badge,
                        isFront = isFront,
                        focalLengthMm = focal,
                        aperture = aperture,
                        hardwareLevelName = hwLevel,
                        sensorPixelArray = pixelArray,
                        maxJpegSize = maxJpeg,
                        maxUltraHdSize = maxUltraHd,
                        maxRawSize = maxRaw,
                        maxVideoSize = maxVideo,
                        maxDigitalZoom = maxZoom.coerceAtLeast(2f),
                        supportsRaw = supportsRaw,
                        supportsUltraHd50Mp = supportsUltraHd,
                        supports10BitHlg = supports10Bit,
                        supportsOis = supportsOis,
                        isoRange = isoRange,
                        exposureRangeNs = expRange,
                        minFocusDistance = minFocus,
                        supports4k60 = supports4k60,
                    )
                )
            } catch (_: Throwable) {}
        }
        return result
    }

    /**
     * Phase 1 Runtime HAL Probe:
     * Inspects actual Camera2 capabilities per camera ID without assuming any vendor key, format, or extension exists:
     * - RAW_SENSOR, RAW10, RAW12, RAW_PRIVATE sizes + frame/stall durations + Maximum-Resolution RAW sizes
     * - PRIVATE_REPROCESSING / YUV_REPROCESSING / inputFormats / valid output formats / stream counts
     * - CameraExtensionCharacteristics (API 31+ HDR/Night/Bokeh/FaceRetouch/Auto)
     * - Full non-`android.*` vendor tag inventory across Request, Result, Session, Physical, and Characteristics keys
     * - System Vulkan hardware level/version/compute readiness & ARM64 ABI / RAM profile
     */
    fun inspectDeviceHalCapabilities(context: Context): DeviceHalReport {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val vulkanCaps = inspectVulkanCapabilities(context)
        val cameraCaps = ArrayList<CameraHalCapabilities>()

        for (id in manager.cameraIdList) {
            try {
                val chars = manager.getCameraCharacteristics(id)
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val maxResMap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                } else null

                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                    else -> "BACK"
                }

                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
                val capNames = caps.map { capabilityName(it) }.sorted()

                val rawSensor = probeFormatSpec(map, ImageFormat.RAW_SENSOR, "RAW_SENSOR")
                val raw10 = probeFormatSpec(map, ImageFormat.RAW10, "RAW10")
                val raw12 = probeFormatSpec(map, ImageFormat.RAW12, "RAW12")
                val rawPrivate = probeFormatSpec(map, ImageFormat.RAW_PRIVATE, "RAW_PRIVATE")

                val maxResRawSensor = maxResMap?.getOutputSizes(ImageFormat.RAW_SENSOR)
                    ?.sortedByDescending { it.width.toLong() * it.height }
                    .orEmpty()
                val maxResRaw10 = maxResMap?.getOutputSizes(ImageFormat.RAW10)
                    ?.sortedByDescending { it.width.toLong() * it.height }
                    .orEmpty()

                val inputFmtInts = map?.inputFormats?.toList().orEmpty()
                val inputFmtNames = inputFmtInts.map { imageFormatName(it) }
                val reprocessPairs = LinkedHashMap<String, List<String>>()
                for (inFmt in inputFmtInts) {
                    val outs = try {
                        map?.getValidOutputFormatsForInput(inFmt)?.map { imageFormatName(it) }.orEmpty()
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    reprocessPairs[imageFormatName(inFmt)] = outs
                }

                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.map { if (it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) "ON" else "OFF" }
                    .orEmpty()
                val oisDataModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES)
                    ?.map { if (it == CameraMetadata.STATISTICS_OIS_DATA_MODE_ON) "OIS_DATA_ON" else "OIS_DATA_OFF" }
                    .orEmpty()

                val dynProfiles = probeDynamicRangeProfiles(chars)
                val highSpeedSpecs = probeHighSpeedVideoSpecs(map)
                val faceModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                    ?.map {
                        when (it) {
                            CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL -> "FULL"
                            CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE -> "SIMPLE"
                            else -> "OFF"
                        }
                    }.orEmpty()
                val abModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
                    ?.map {
                        when (it) {
                            CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ -> "50HZ"
                            CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ -> "60HZ"
                            CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO -> "AUTO"
                            else -> "OFF"
                        }
                    }.orEmpty()
                val vendorCharVals = probeVendorCharacteristicsValues(chars)

                val (extensions, extNote) = probeExtensions(manager, id)
                val vendorTags = probeVendorTags(chars)

                val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    chars.physicalCameraIds.sorted()
                } else emptyList()

                val cfa = when (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB -> "RGB"
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO -> "MONO"
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_NIR -> "NIR"
                    else -> "UNKNOWN"
                }

                val tsSource = when (chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)) {
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
                    else -> "OTHER"
                }

                cameraCaps.add(
                    CameraHalCapabilities(
                        cameraId = id,
                        facing = facing,
                        hardwareLevel = hwLevelName(chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)),
                        focalLengthMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f,
                        aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f,
                        sensorPixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: Size(0, 0),
                        cfaPatternName = cfa,
                        whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 0,
                        timestampSource = tsSource,
                        capabilityNames = capNames,
                        rawSensor = rawSensor,
                        raw10 = raw10,
                        raw12 = raw12,
                        rawPrivate = rawPrivate,
                        maxResRawSensorSizes = maxResRawSensor,
                        maxResRaw10Sizes = maxResRaw10,
                        supportsPrivateReprocessing = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING),
                        supportsYuvReprocessing = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING),
                        supportsBurstCapture = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE),
                        supportsReadSensorSettings = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS),
                        supportsUltraHighRes = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR),
                        supportsLogicalMultiCamera = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                            caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA),
                        physicalCameraIds = physicalIds,
                        maxNumInputStreams = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_INPUT_STREAMS) ?: 0,
                        maxNumOutputRaw = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_RAW) ?: 0,
                        maxNumOutputProc = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC) ?: 0,
                        maxNumOutputProcStalling = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC_STALLING) ?: 0,
                        pipelineMaxDepth = (chars.get(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH)?.toInt() ?: 0) and 0xFF,
                        inputFormats = inputFmtNames,
                        reprocessPairs = reprocessPairs,
                        oisModes = oisModes,
                        oisDataModes = oisDataModes,
                        dynamicRangeProfiles = dynProfiles,
                        highSpeedVideoSpecs = highSpeedSpecs,
                        faceDetectModes = faceModes,
                        antibandingModes = abModes,
                        vendorCharacteristicsValues = vendorCharVals,
                        extensions = extensions,
                        extensionProbeNote = extNote,
                        vendorTags = vendorTags,
                    )
                )
            } catch (_: Throwable) {}
        }

        val concurrentSets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                manager.concurrentCameraIds.map { set -> set.sorted() }
            } catch (_: Throwable) {
                emptyList()
            }
        } else emptyList()

        return DeviceHalReport(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            device = Build.DEVICE,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            activeStillBackend = VulkanComputeStillPipeline().activePipelineLabel(),
            vulkan = vulkanCaps,
            concurrentCameraSets = concurrentSets,
            liveResultTagSnapshot = liveResultTagSnapshot,
            cameras = cameraCaps,
        )
    }

    @Volatile
    var liveResultTagSnapshot: Map<String, String> = emptyMap()
        private set

    private val liveProbeTargetKeys = setOf(
        // Histogram & Video Log
        "xiaomi.histogram.stats.rgb",
        "xiaomi.histogram.stats",
        "xiaomi.histogram.stats.g",
        "xiaomi.pro.video.histogram.stats.enabled",
        "xiaomi.pro.video.log.enabled",
        // AI Scene Detection (Xiaomi ASD, MISD & MediaTek ASD) + Lens Smudge ADD
        "xiaomi.ai.asd.enabled",
        "xiaomi.ai.asd.sceneDetected",
        "xiaomi.ai.asd.sceneApplied",
        "xiaomi.ai.asd.availableSceneMode",
        "xiaomi.ai.asd.algoSceneDetectedMoon",
        "xiaomi.ai.asd.algoSceneDetectedDocument",
        "xiaomi.ai.asd.algoSceneDetectedIndoor",
        "xiaomi.ai.asd.algoSceneDetectedFireworks",
        "xiaomi.ai.misd.NonSemanticScene",
        "xiaomi.ai.misd.StateScene",
        "xiaomi.ai.misd.superNightCaptureMode",
        "xiaomi.ai.misd.ultraWideRecommended",
        "xiaomi.ai.add.enabled",
        "xiaomi.ai.add.lensDirtyDetected",
        "com.mediatek.facefeature.asdmode",
        "com.mediatek.facefeature.asdresult",
        // SuperNight & HDR
        "xiaomi.supernight.enabled",
        "xiaomi.supernight.checker",
        "xiaomi.supernight.luxindex",
        "xiaomi.supernight.evindexreal",
        "xiaomi.mivi.supernight.mode",
        "com.mediatek.hdrfeature.hdrDetectionResult",
        // Phase 5C: APU TrackingAF, Object Tracking & Eye Tracking
        "com.mediatek.trackingaffeature.trackingafMode",
        "com.mediatek.trackingaffeature.trackingafTarget",
        "com.mediatek.trackingaffeature.trackingafNoObject",
        "com.xiaomi.objectTrackingConfig.FeatureEnable",
        "com.xiaomi.objectTrackingConfig.Enable",
        "com.xiaomi.objectTrackingConfig.eyeEnable",
        "com.xiaomi.objectTrackingResults.ResultROI",
        "com.xiaomi.objectTrackingResults.TrackerClass",
        "com.xiaomi.objectTrackingResults.TrackerMode",
        "com.xiaomi.objectEyeResults.EyePosition",
        "com.xiaomi.cinematicIntellFocus.Results",
        "com.xiaomi.cinematicIntellFocus.Results4AF",
        // Phase 5C: Portrait, VSDOF, MiBokeh, Relighting & Video Bokeh
        "com.mediatek.multicamfeature.multiCamFeatureMode",
        "com.mediatek.stereofeature.resultdoflevel",
        "com.mediatek.stereofeature.stereowarning",
        "com.mediatek.vsdoffeature.vsdofFeatureWarning",
        "com.xiaomi.algo.mibokehEnable",
        "com.xiaomi.algo.bokeh.fNumberApplied",
        "xiaomi.bokeh.MDMode",
        "xiaomi.portrait.lighting",
        "xiaomi.ai.segment.enabled",
        "com.xiaomi.algo.videoBokehRearEnabled",
        "com.xiaomi.algo.videoBokehFrontEnabled",
        "com.xiaomi.capabilities.mfnr_bokeh_supported",
        "com.xiaomi.camera.supportedfeatures.bokehRelightModes",
        // Phase 5C: Native Beauty / Skin Smooth
        "xiaomi.beauty.skinSmoothRatio",
        "com.xiaomi.algo.beautySkinSmoothRatio",
        "xiaomi.beauty.beautyMode",
        "xiaomi.beauty.beautyLevelApplied",
        "xiaomi.beauty.Spotless",
        "xiaomi.protraitrepair.enabled",
        // Phase 5C: Native ISP Super-Res / AIUR / Video AINR / UW LDC / SDK flags
        "xiaomi.superResolution.enabled",
        "xiaomi.hdr.sr.enabled",
        "xiaomi.quad.raw.sr.enabled",
        "xiaomi.aiur.enabled",
        "com.xiaomi.camera.supportedfeatures.AIEnhancementVersion",
        "com.mediatek.videoainrfeature.videoAinrModes",
        "xiaomi.distortion.ultraWideDistortionLevel",
        "com.xiaomi.camera.sdk.enabled",
        "com.xiaomi.mivi2.miui3rd",
        // Thermal / Tripod / Face / Flicker / JPEGR
        "xiaomi.thermal.IsOnTripod",
        "xiaomi.thermal.thermalLevel",
        "xiaomi.ai.misd.zslMcBandingType",
        "xiaomi.ae.average.face.luma",
        "com.xiaomi.sessionparams.jpegrEnable",
        "com.xiaomi.camera.sdk.thirdJpegrEnabled",
        "com.xiaomi.sessionparams.stylizationType",
        "xiaomi.statistics.faceRectangles",
    )

    fun recordLiveCaptureResultProbe(cameraId: String, result: TotalCaptureResult, modeLabel: String = "PHOTO") {
        try {
            val snap = LinkedHashMap<String, String>()
            snap["_cameraId"] = cameraId
            snap["_mode"] = modeLabel
            val flicker = result.get(CaptureResult.STATISTICS_SCENE_FLICKER)
            snap["android.statistics.sceneFlicker"] = when (flicker) {
                CaptureResult.STATISTICS_SCENE_FLICKER_50HZ -> "50HZ"
                CaptureResult.STATISTICS_SCENE_FLICKER_60HZ -> "60HZ"
                CaptureResult.STATISTICS_SCENE_FLICKER_NONE -> "NONE"
                else -> "null"
            }
            val faces = result.get(CaptureResult.STATISTICS_FACES)
            snap["android.statistics.faces"] = "count=${faces?.size ?: 0}"

            for (key in result.keys) {
                val name = key.name
                if (name in liveProbeTargetKeys) {
                    val v = try { result.get(key) } catch (_: Throwable) { null }
                    snap[name] = formatMetadataValue(v)
                }
            }
            liveResultTagSnapshot = snap
        } catch (_: Throwable) {}
    }

    fun buildCompactLiveProbeSummary(): String {
        val snap = liveResultTagSnapshot
        if (snap.isEmpty()) return "Live probe pending..."
        fun badge(shortName: String, vararg keys: String): String {
            val hit = keys.firstNotNullOfOrNull { k -> snap[k]?.takeIf { it != "null" } }
            return if (hit != null) "$shortName=OK($hit)" else "$shortName=null"
        }
        return listOf(
            badge("ASD", "xiaomi.ai.asd.sceneDetected", "com.mediatek.facefeature.asdresult"),
            badge("Dirty", "xiaomi.ai.add.lensDirtyDetected"),
            badge("TrackAF", "com.mediatek.trackingaffeature.trackingafTarget", "com.xiaomi.objectTrackingResults.ResultROI"),
            badge("Eye", "com.xiaomi.objectEyeResults.EyePosition"),
            badge("Beauty", "xiaomi.beauty.skinSmoothRatio", "com.xiaomi.algo.beautySkinSmoothRatio"),
            badge("VSDOF", "com.mediatek.stereofeature.resultdoflevel", "com.mediatek.vsdoffeature.vsdofFeatureWarning"),
            badge("AINR", "com.mediatek.videoainrfeature.videoAinrModes"),
            badge("HistRGB", "xiaomi.histogram.stats.rgb"),
        ).joinToString(" · ")
    }

    fun supportsExtension(context: Context, cameraId: String, extensionMode: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            mgr.getCameraExtensionCharacteristics(cameraId).supportedExtensions.contains(extensionMode)
        } catch (_: Throwable) {
            false
        }
    }

    fun findVsdofStereoCameraId(context: Context): String? {
        return try {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in mgr.cameraIdList) {
                val chars = mgr.getCameraCharacteristics(id)
                val hasVsdof = chars.keys.any { it.name.contains("vsdoffeature", ignoreCase = true) } ||
                    chars.availableCaptureRequestKeys.any { it.name.contains("vsdoffeature", ignoreCase = true) }
                if (hasVsdof) return id
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun probeDynamicRangeProfiles(chars: CameraCharacteristics): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return emptyList()
        val profiles = try {
            chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles.orEmpty()
        } catch (_: Throwable) {
            emptySet()
        }
        return profiles.map { p ->
            when (p) {
                DynamicRangeProfiles.STANDARD -> "STANDARD"
                DynamicRangeProfiles.HLG10 -> "HLG10"
                DynamicRangeProfiles.HDR10 -> "HDR10"
                DynamicRangeProfiles.HDR10_PLUS -> "HDR10_PLUS"
                DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF -> "DV_10B_REF"
                DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF_PO -> "DV_10B_REF_PO"
                DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM -> "DV_10B_OEM"
                DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM_PO -> "DV_10B_OEM_PO"
                DynamicRangeProfiles.DOLBY_VISION_8B_HDR_REF -> "DV_8B_REF"
                DynamicRangeProfiles.DOLBY_VISION_8B_HDR_REF_PO -> "DV_8B_REF_PO"
                DynamicRangeProfiles.DOLBY_VISION_8B_HDR_OEM -> "DV_8B_OEM"
                DynamicRangeProfiles.DOLBY_VISION_8B_HDR_OEM_PO -> "DV_8B_OEM_PO"
                else -> "PROFILE_0x${p.toString(16)}"
            }
        }.sorted()
    }

    private fun probeHighSpeedVideoSpecs(map: android.hardware.camera2.params.StreamConfigurationMap?): List<String> {
        if (map == null) return emptyList()
        return try {
            map.highSpeedVideoSizes
                ?.sortedByDescending { it.width.toLong() * it.height }
                ?.map { sz ->
                    val ranges = try {
                        map.getHighSpeedVideoFpsRangesFor(sz)?.joinToString(",") { "${it.lower}-${it.upper}fps" } ?: ""
                    } catch (_: Throwable) { "" }
                    "${sz.width}x${sz.height}@[$ranges]"
                }.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun probeVendorCharacteristicsValues(chars: CameraCharacteristics): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val regex = Regex("vsdof|doflevel|bokehRelight|videolog|hdr10p|videoAinr|jpegr|livephoto|stylization|dualcal|histogram|supernight|hfps|smvr", RegexOption.IGNORE_CASE)
        try {
            for (k in chars.keys) {
                val name = k.name
                if (!name.startsWith("android.") && regex.containsMatchIn(name)) {
                    val v = try { chars.get(k) } catch (_: Throwable) { null }
                    out[name] = formatMetadataValue(v)
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun formatMetadataValue(v: Any?): String {
        if (v == null) return "null"
        return when (v) {
            is ByteArray -> "byte[${v.size}]: ${v.take(12).joinToString(",")}" + if (v.size > 12) ",..." else ""
            is IntArray -> "int[${v.size}]: ${v.take(12).joinToString(",")}" + if (v.size > 12) ",..." else ""
            is FloatArray -> "float[${v.size}]: ${v.take(8).joinToString(",") { "%.3f".format(it) }}" + if (v.size > 8) ",..." else ""
            is LongArray -> "long[${v.size}]: ${v.take(8).joinToString(",")}" + if (v.size > 8) ",..." else ""
            is Array<*> -> "arr[${v.size}]: ${v.take(6).joinToString(",")}" + if (v.size > 6) ",..." else ""
            else -> v.toString().take(120)
        }
    }

    fun buildHalReport(context: Context): String {
        val report = inspectDeviceHalCapabilities(context)
        return formatHalReportText(report)
    }

    fun formatHalReportText(report: DeviceHalReport): String = buildString {
        appendLine("=====================================================================")
        appendLine("LumaPro Phase 5A — Camera2 HAL, Live Vendor Tags & Dual-Queue Vulkan")
        appendLine("=====================================================================")
        appendLine("Device       : ${report.manufacturer} ${report.model} (${report.device})")
        appendLine("Android      : ${report.androidRelease} (API ${report.sdkInt})")
        appendLine("Active Path  : ${report.activeStillBackend}")
        appendLine("Legacy GL    : REMOVED (Phase 4 cutover complete)")
        appendLine("Native Lib   : loaded=${NativeRawPipeline.isNativeLoaded}${NativeRawPipeline.loadError?.let { " err=$it" } ?: ""}")
        appendLine("Vulkan Engine: ${NativeRawPipeline.getVulkanEngineSummary()}")
        appendLine("ABIs         : ${report.vulkan.supportedAbis.joinToString(", ")}")
        appendLine("Memory       : totalRAM=${"%.1f".format(report.vulkan.totalRamGb)} GB, largeHeap=${report.vulkan.appLargeHeapMb} MB")
        appendLine(
            "Vulkan (OS)  : hasFeature=${report.vulkan.hasVulkanLevel}, hwLevel=${report.vulkan.vulkanHardwareLevel}, " +
                "version=${report.vulkan.vulkanVersionDecoded} (0x${report.vulkan.vulkanVersionRaw.toString(16)}), " +
                "computeLevel=${report.vulkan.vulkanComputeLevel}, deqp=0x${report.vulkan.vulkanDeqpLevel.toString(16)}"
        )
        append(NativeRawPipeline.probeVulkanFullReport())
        appendLine(
            "ConcurrentIDs: ${
                if (report.concurrentCameraSets.isEmpty()) "(none)"
                else report.concurrentCameraSets.joinToString(" | ") { "[${it.joinToString("+")}]" }
            }"
        )
        if (report.liveResultTagSnapshot.isNotEmpty()) {
            appendLine("--- Live TotalCaptureResult Vendor-Tag Readback (Phase 5C Probe) ---")
            report.liveResultTagSnapshot.forEach { (k, v) ->
                appendLine("  LIVE $k = $v")
            }
        }
        append(RodinNativeFeatureRegistry.buildReportSection())
        appendLine("Summary      : ${report.compactBadgeSummary()}")
        appendLine()

        report.cameras.forEach { c ->
            appendLine("---------------------------------------------------------------------")
            appendLine(
                "Camera ID=${c.cameraId} [${c.facing}] HW=${c.hardwareLevel} " +
                    "f/${"%.2f".format(c.aperture)} ${"%.2f".format(c.focalLengthMm)}mm " +
                    "PixelArray=${c.sensorPixelArray.width}x${c.sensorPixelArray.height} CFA=${c.cfaPatternName} " +
                    "White=${c.whiteLevel} TS=${c.timestampSource}"
            )
            appendLine("  Capabilities : ${c.capabilityNames.joinToString(", ")}")
            appendLine(
                "  Streams/Depth: maxIn=${c.maxNumInputStreams}, maxRawOut=${c.maxNumOutputRaw}, " +
                    "maxProcOut=${c.maxNumOutputProc}, maxStallOut=${c.maxNumOutputProcStalling}, pipeDepth=${c.pipelineMaxDepth}"
            )
            appendLine(
                "  Reprocessing : PRIVATE=${c.supportsPrivateReprocessing}, YUV=${c.supportsYuvReprocessing}, " +
                    "BURST=${c.supportsBurstCapture}, READ_SETTINGS=${c.supportsReadSensorSettings}, " +
                    "ULTRA_HIGH_RES=${c.supportsUltraHighRes}"
            )
            if (c.inputFormats.isNotEmpty()) {
                appendLine("  InputFormats : ${c.inputFormats.joinToString(", ")}")
                c.reprocessPairs.forEach { (inFmt, outs) ->
                    appendLine("    Reprocess $inFmt -> [${outs.joinToString(", ")}]")
                }
            }
            if (c.supportsLogicalMultiCamera || c.physicalCameraIds.isNotEmpty()) {
                appendLine("  PhysicalIDs  : ${c.physicalCameraIds.joinToString(", ").ifBlank { "(none)" }}")
            }
            appendLine("  OIS          : modes=${c.oisModes}, dataModes=${c.oisDataModes}")
            appendLine("  10-Bit HDR   : profiles=${c.dynamicRangeProfiles.ifEmpty { listOf("STANDARD_ONLY") }}")
            appendLine("  HighSpeedVid : ${c.highSpeedVideoSpecs.ifEmpty { listOf("(none)") }.joinToString(" | ")}")
            appendLine("  Face/Band    : faceModes=${c.faceDetectModes}, antibanding=${c.antibandingModes}")
            if (c.vendorCharacteristicsValues.isNotEmpty()) {
                appendLine("  Vendor Chars Live Values (${c.vendorCharacteristicsValues.size}):")
                c.vendorCharacteristicsValues.forEach { (k, v) ->
                    appendLine("    C $k = $v")
                }
            }

            fun appendRawSpec(spec: FormatStreamSpec) {
                if (spec.sizes.isEmpty()) {
                    appendLine("  ${spec.formatName.padEnd(11)}: (not supported)")
                } else {
                    val sizesStr = spec.sizes.joinToString(", ") { "${it.width}x${it.height}" }
                    val durStr = spec.maxSizeMinFrameDurationMs?.let { "minFrame=${"%.1f".format(it)}ms" } ?: "minFrame=?"
                    val stallStr = spec.maxSizeStallDurationMs?.let { "stall=${"%.1f".format(it)}ms" } ?: "stall=?"
                    appendLine("  ${spec.formatName.padEnd(11)}: [$sizesStr] ($durStr, $stallStr)")
                }
            }
            appendRawSpec(c.raw10)
            appendRawSpec(c.rawSensor)
            appendRawSpec(c.raw12)
            appendRawSpec(c.rawPrivate)
            if (c.maxResRaw10Sizes.isNotEmpty() || c.maxResRawSensorSizes.isNotEmpty()) {
                appendLine(
                    "  MaxRes RAW   : RAW10=[${c.maxResRaw10Sizes.joinToString { "${it.width}x${it.height}" }}] " +
                        "RAW_SENSOR=[${c.maxResRawSensorSizes.joinToString { "${it.width}x${it.height}" }}]"
                )
            }

            appendLine("  Extensions   : ${c.extensionProbeNote} (count=${c.extensions.size})")
            c.extensions.forEach { ext ->
                appendLine(
                    "    - ${ext.name} (id=${ext.extensionId}): postview=${ext.postviewAvailable}, " +
                        "progress=${ext.captureProgressAvailable}, " +
                        "jpegMax=${ext.jpegSizes.firstOrNull()?.let { "${it.width}x${it.height}" } ?: "none"}, " +
                        "yuvMax=${ext.yuvSizes.firstOrNull()?.let { "${it.width}x${it.height}" } ?: "none"}, " +
                        "reqKeys=${ext.requestKeyNames.size}"
                )
            }

            val vt = c.vendorTags
            appendLine(
                "  Vendor Tags  : totalUnique=${vt.allUniqueVendorKeys.size} " +
                    "(MTK=${vt.mediatekKeys.size}, Xiaomi=${vt.xiaomiKeys.size}, QCOM=${vt.qcomKeys.size}, Other=${vt.otherVendorKeys.size}) | " +
                    "Req=${vt.requestKeys.size}, Res=${vt.resultKeys.size}, Sess=${vt.sessionKeys.size}, " +
                    "Phys=${vt.physicalRequestKeys.size}, Chars=${vt.characteristicsKeys.size}"
            )
            val interestingRegex = Regex("zsl|mfnr|remosaic|hdr|raw|shdr|ais|nr|ois|eis|opmode|supernight|isp|bayer|gain|sat|sharp|lut|vsdof|jpegr|log|histogram|tripod", RegexOption.IGNORE_CASE)
            val highlighted = vt.allUniqueVendorKeys.filter { interestingRegex.containsMatchIn(it) }
            if (highlighted.isNotEmpty()) {
                appendLine("  High-Value Vendor Keys (${highlighted.size}):")
                highlighted.forEach { k -> appendLine("    * $k") }
            }
            if (vt.sessionKeys.isNotEmpty()) {
                appendLine("  Vendor Session Keys (${vt.sessionKeys.size}):")
                vt.sessionKeys.forEach { k -> appendLine("    S $k") }
            }
            if (vt.requestKeys.isNotEmpty()) {
                appendLine("  All Vendor Request Keys (${vt.requestKeys.size}):")
                vt.requestKeys.forEach { k -> appendLine("    Q $k") }
            }
            if (vt.resultKeys.isNotEmpty()) {
                appendLine("  All Vendor Result Keys (${vt.resultKeys.size}):")
                vt.resultKeys.forEach { k -> appendLine("    R $k") }
            }
            appendLine()
        }
    }

    fun formatHalReportJson(report: DeviceHalReport): String {
        val root = JSONObject()
        root.put("manufacturer", report.manufacturer)
        root.put("model", report.model)
        root.put("device", report.device)
        root.put("androidRelease", report.androidRelease)
        root.put("sdkInt", report.sdkInt)
        root.put("activeStillBackend", report.activeStillBackend)
        root.put("legacyGlStillsRemoved", true)
        root.put("nativeLibLoaded", NativeRawPipeline.isNativeLoaded)
        root.put("vulkanComputeReady", NativeRawPipeline.isVulkanComputeReady())
        root.put("vulkanEngineSummary", NativeRawPipeline.getVulkanEngineSummary())
        root.put("nativeVulkanSummary", NativeRawPipeline.probeVulkanSummary())
        root.put("nativeVulkanReport", NativeRawPipeline.probeVulkanFullReport())
        root.put("concurrentCameraSets", JSONArray(report.concurrentCameraSets.map { JSONArray(it) }))
        val liveObj = JSONObject()
        report.liveResultTagSnapshot.forEach { (k, v) -> liveObj.put(k, v) }
        root.put("liveResultTagSnapshot", liveObj)

        val vk = JSONObject().apply {
            put("hasVulkanLevel", report.vulkan.hasVulkanLevel)
            put("vulkanHardwareLevel", report.vulkan.vulkanHardwareLevel)
            put("vulkanVersionDecoded", report.vulkan.vulkanVersionDecoded)
            put("vulkanVersionRaw", report.vulkan.vulkanVersionRaw)
            put("vulkanComputeLevel", report.vulkan.vulkanComputeLevel)
            put("vulkanDeqpLevel", report.vulkan.vulkanDeqpLevel)
            put("supportedAbis", JSONArray(report.vulkan.supportedAbis))
            put("totalRamGb", report.vulkan.totalRamGb)
            put("appLargeHeapMb", report.vulkan.appLargeHeapMb)
        }
        root.put("vulkan", vk)

        val camsArr = JSONArray()
        report.cameras.forEach { c ->
            val obj = JSONObject()
            obj.put("cameraId", c.cameraId)
            obj.put("facing", c.facing)
            obj.put("hardwareLevel", c.hardwareLevel)
            obj.put("focalLengthMm", c.focalLengthMm)
            obj.put("aperture", c.aperture)
            obj.put("sensorPixelArray", "${c.sensorPixelArray.width}x${c.sensorPixelArray.height}")
            obj.put("cfaPattern", c.cfaPatternName)
            obj.put("whiteLevel", c.whiteLevel)
            obj.put("timestampSource", c.timestampSource)
            obj.put("capabilities", JSONArray(c.capabilityNames))
            obj.put("raw10Sizes", JSONArray(c.raw10.sizes.map { "${it.width}x${it.height}" }))
            obj.put("raw10MinFrameMs", c.raw10.maxSizeMinFrameDurationMs)
            obj.put("raw10StallMs", c.raw10.maxSizeStallDurationMs)
            obj.put("rawSensorSizes", JSONArray(c.rawSensor.sizes.map { "${it.width}x${it.height}" }))
            obj.put("rawSensorMinFrameMs", c.rawSensor.maxSizeMinFrameDurationMs)
            obj.put("rawSensorStallMs", c.rawSensor.maxSizeStallDurationMs)
            obj.put("raw12Sizes", JSONArray(c.raw12.sizes.map { "${it.width}x${it.height}" }))
            obj.put("rawPrivateSizes", JSONArray(c.rawPrivate.sizes.map { "${it.width}x${it.height}" }))
            obj.put("maxResRaw10Sizes", JSONArray(c.maxResRaw10Sizes.map { "${it.width}x${it.height}" }))
            obj.put("maxResRawSensorSizes", JSONArray(c.maxResRawSensorSizes.map { "${it.width}x${it.height}" }))
            obj.put("supportsPrivateReprocessing", c.supportsPrivateReprocessing)
            obj.put("supportsYuvReprocessing", c.supportsYuvReprocessing)
            obj.put("supportsBurstCapture", c.supportsBurstCapture)
            obj.put("supportsReadSensorSettings", c.supportsReadSensorSettings)
            obj.put("supportsUltraHighRes", c.supportsUltraHighRes)
            obj.put("supportsLogicalMultiCamera", c.supportsLogicalMultiCamera)
            obj.put("physicalCameraIds", JSONArray(c.physicalCameraIds))
            obj.put("maxNumInputStreams", c.maxNumInputStreams)
            obj.put("maxNumOutputRaw", c.maxNumOutputRaw)
            obj.put("maxNumOutputProc", c.maxNumOutputProc)
            obj.put("maxNumOutputProcStalling", c.maxNumOutputProcStalling)
            obj.put("pipelineMaxDepth", c.pipelineMaxDepth)
            obj.put("inputFormats", JSONArray(c.inputFormats))
            val reprocObj = JSONObject()
            c.reprocessPairs.forEach { (k, v) -> reprocObj.put(k, JSONArray(v)) }
            obj.put("reprocessPairs", reprocObj)
            obj.put("oisModes", JSONArray(c.oisModes))
            obj.put("oisDataModes", JSONArray(c.oisDataModes))
            obj.put("dynamicRangeProfiles", JSONArray(c.dynamicRangeProfiles))
            obj.put("highSpeedVideoSpecs", JSONArray(c.highSpeedVideoSpecs))
            obj.put("faceDetectModes", JSONArray(c.faceDetectModes))
            obj.put("antibandingModes", JSONArray(c.antibandingModes))
            val vcObj = JSONObject()
            c.vendorCharacteristicsValues.forEach { (k, v) -> vcObj.put(k, v) }
            obj.put("vendorCharacteristicsValues", vcObj)

            val extsArr = JSONArray()
            c.extensions.forEach { e ->
                extsArr.put(
                    JSONObject().apply {
                        put("id", e.extensionId)
                        put("name", e.name)
                        put("postviewAvailable", e.postviewAvailable)
                        put("captureProgressAvailable", e.captureProgressAvailable)
                        put("jpegSizes", JSONArray(e.jpegSizes.map { "${it.width}x${it.height}" }))
                        put("yuvSizes", JSONArray(e.yuvSizes.map { "${it.width}x${it.height}" }))
                        put("requestKeys", JSONArray(e.requestKeyNames))
                    }
                )
            }
            obj.put("extensions", extsArr)
            obj.put("extensionProbeNote", c.extensionProbeNote)

            val vtObj = JSONObject().apply {
                put("requestKeys", JSONArray(c.vendorTags.requestKeys))
                put("resultKeys", JSONArray(c.vendorTags.resultKeys))
                put("sessionKeys", JSONArray(c.vendorTags.sessionKeys))
                put("physicalRequestKeys", JSONArray(c.vendorTags.physicalRequestKeys))
                put("characteristicsKeys", JSONArray(c.vendorTags.characteristicsKeys))
            }
            obj.put("vendorTags", vtObj)
            camsArr.put(obj)
        }
        root.put("cameras", camsArr)
        return root.toString(2)
    }

    private fun probeFormatSpec(
        map: android.hardware.camera2.params.StreamConfigurationMap?,
        formatCode: Int,
        formatName: String,
    ): FormatStreamSpec {
        if (map == null) return FormatStreamSpec(formatName, formatCode, emptyList(), null, null)
        val sizes = try {
            map.getOutputSizes(formatCode)?.sortedByDescending { it.width.toLong() * it.height }.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        val top = sizes.firstOrNull()
        val minFrameMs = if (top != null) {
            try {
                map.getOutputMinFrameDuration(formatCode, top).takeIf { it > 0L }?.let { it / 1_000_000.0 }
            } catch (_: Throwable) { null }
        } else null
        val stallMs = if (top != null) {
            try {
                map.getOutputStallDuration(formatCode, top).takeIf { it >= 0L }?.let { it / 1_000_000.0 }
            } catch (_: Throwable) { null }
        } else null
        return FormatStreamSpec(formatName, formatCode, sizes, minFrameMs, stallMs)
    }

    private fun probeExtensions(manager: CameraManager, cameraId: String): Pair<List<ExtensionProbeResult>, String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return emptyList<ExtensionProbeResult>() to "API < 31 (CameraExtensionCharacteristics unavailable)"
        }
        return try {
            val extChars = manager.getCameraExtensionCharacteristics(cameraId)
            val supported = extChars.supportedExtensions
            if (supported.isEmpty()) {
                return emptyList<ExtensionProbeResult>() to "supportedExtensions=[] (ROM/HAL exposes no Camera2 Extensions)"
            }
            val list = supported.map { extId ->
                val jpeg = try {
                    extChars.getExtensionSupportedSizes(extId, ImageFormat.JPEG)
                        .sortedByDescending { it.width.toLong() * it.height }
                } catch (_: Throwable) { emptyList() }
                val yuv = try {
                    extChars.getExtensionSupportedSizes(extId, ImageFormat.YUV_420_888)
                        .sortedByDescending { it.width.toLong() * it.height }
                } catch (_: Throwable) { emptyList() }
                val postview = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    try { extChars.isPostviewAvailable(extId) } catch (_: Throwable) { false }
                } else false
                val progress = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    try { extChars.isCaptureProcessProgressAvailable(extId) } catch (_: Throwable) { false }
                } else false
                val reqKeys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    try { extChars.getAvailableCaptureRequestKeys(extId).map { it.name }.sorted() } catch (_: Throwable) { emptyList() }
                } else emptyList()
                ExtensionProbeResult(
                    extensionId = extId,
                    name = extensionName(extId),
                    jpegSizes = jpeg,
                    yuvSizes = yuv,
                    postviewAvailable = postview,
                    captureProgressAvailable = progress,
                    requestKeyNames = reqKeys,
                )
            }
            list to "OK"
        } catch (t: Throwable) {
            emptyList<ExtensionProbeResult>() to "Probe error: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun probeVendorTags(chars: CameraCharacteristics): VendorTagInventory {
        fun isVendorKey(name: String): Boolean = !name.startsWith("android.")

        val req = try {
            chars.availableCaptureRequestKeys.map { it.name }.filter(::isVendorKey).sorted()
        } catch (_: Throwable) { emptyList() }

        val res = try {
            chars.availableCaptureResultKeys.map { it.name }.filter(::isVendorKey).sorted()
        } catch (_: Throwable) { emptyList() }

        val sess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                chars.availableSessionKeys.map { it.name }.filter(::isVendorKey).sorted()
            } catch (_: Throwable) { emptyList() }
        } else emptyList()

        val phys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                chars.availablePhysicalCameraRequestKeys.map { it.name }.filter(::isVendorKey).sorted()
            } catch (_: Throwable) { emptyList() }
        } else emptyList()

        val stat = try {
            chars.keys.map { it.name }.filter(::isVendorKey).sorted()
        } catch (_: Throwable) { emptyList() }

        return VendorTagInventory(
            requestKeys = req,
            resultKeys = res,
            sessionKeys = sess,
            physicalRequestKeys = phys,
            characteristicsKeys = stat,
        )
    }

    private fun inspectVulkanCapabilities(context: Context): VulkanSystemCapabilities {
        val pm = context.packageManager
        val features = try { pm.systemAvailableFeatures.orEmpty() } catch (_: Throwable) { emptyArray() }
        fun featureVersion(name: String): Int = features.firstOrNull { it.name == name }?.version ?: -1

        val hasVk = pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
        val hwLevel = featureVersion(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
        val vkVerRaw = featureVersion(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)
        val vkCompute = featureVersion(PackageManager.FEATURE_VULKAN_HARDWARE_COMPUTE)
        val vkDeqp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            featureVersion(PackageManager.FEATURE_VULKAN_DEQP_LEVEL)
        } else -1

        val vkDecoded = if (vkVerRaw > 0) {
            val major = (vkVerRaw ushr 22) and 0x3FF
            val minor = (vkVerRaw ushr 12) and 0x3FF
            val patch = vkVerRaw and 0xFFF
            "$major.$minor.$patch"
        } else "none"

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
        val largeHeapMb = am?.largeMemoryClass ?: 0

        return VulkanSystemCapabilities(
            hasVulkanLevel = hasVk,
            vulkanHardwareLevel = hwLevel,
            vulkanVersionDecoded = vkDecoded,
            vulkanVersionRaw = vkVerRaw,
            vulkanComputeLevel = vkCompute,
            vulkanDeqpLevel = vkDeqp,
            supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            totalRamGb = totalRamGb,
            appLargeHeapMb = largeHeapMb,
        )
    }

    private fun hwLevelName(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "LEGACY"
    }

    private fun capabilityName(cap: Int): String = when (cap) {
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "HIGH_SPEED_VIDEO"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "MONOCHROME"
        13 -> "SECURE_IMAGE_DATA"
        14 -> "SYSTEM_CAMERA"
        15 -> "OFFLINE_PROCESSING"
        16 -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        17 -> "REMOSAIC_REPROCESSING"
        18 -> "DYNAMIC_RANGE_TEN_BIT"
        19 -> "STREAM_USE_CASE"
        20 -> "COLOR_SPACE_PROFILES"
        else -> "CAP_$cap"
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun extensionName(extId: Int): String = when (extId) {
        CameraExtensionCharacteristics.EXTENSION_AUTOMATIC -> "AUTOMATIC"
        CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH -> "FACE_RETOUCH"
        CameraExtensionCharacteristics.EXTENSION_BOKEH -> "BOKEH"
        CameraExtensionCharacteristics.EXTENSION_HDR -> "HDR"
        CameraExtensionCharacteristics.EXTENSION_NIGHT -> "NIGHT"
        else -> "EXT_$extId"
    }

    @SuppressLint("InlinedApi")
    private fun imageFormatName(fmt: Int): String = when (fmt) {
        ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
        ImageFormat.RAW10 -> "RAW10"
        ImageFormat.RAW12 -> "RAW12"
        ImageFormat.RAW_PRIVATE -> "RAW_PRIVATE"
        ImageFormat.YUV_420_888 -> "YUV_420_888"
        ImageFormat.PRIVATE -> "PRIVATE"
        ImageFormat.JPEG -> "JPEG"
        ImageFormat.HEIC -> "HEIC"
        ImageFormat.YCBCR_P010 -> "YCBCR_P010"
        ImageFormat.JPEG_R -> "JPEG_R"
        else -> "FMT_$fmt"
    }
}
