package com.lumapro.camera.model

import android.util.Range
import android.util.Size

data class LensInfo(
    val cameraId: String,
    val labelAr: String,
    val zoomLabel: String,
    val isFront: Boolean,
    val focalLengthMm: Float,
    val aperture: Float,
    val hardwareLevelName: String,
    val sensorPixelArray: Size,
    val maxJpegSize: Size,
    val maxUltraHdSize: Size?,
    val maxRawSize: Size?,
    val maxVideoSize: Size,
    val maxDigitalZoom: Float,
    val supportsRaw: Boolean,
    val supportsUltraHd50Mp: Boolean,
    val supports10BitHlg: Boolean,
    val supportsOis: Boolean,
    val isoRange: Range<Int>,
    val exposureRangeNs: Range<Long>,
    val minFocusDistance: Float,
    val supports4k60: Boolean,
) {
    val maxMegapixels: Double
        get() {
            val best = maxUltraHdSize ?: maxJpegSize
            return (best.width.toDouble() * best.height.toDouble()) / 1_000_000.0
        }
}

enum class CameraMode(val labelAr: String, val isVideo: Boolean) {
    CINEMA_LOG("سينما", true),
    VIDEO("فيديو", true),
    PHOTO("صور", false),
    ULTRA_50MP("50MP", false),
    NIGHT_MFNR("ليلي", false),
}

enum class PhotoCaptureFormat(val labelAr: String, val badge: String) {
    XYDRI_SUPER_RES("50MP Sabre", "50MP"),
    XYDRI_RAW_HDR("12MP Sabre", "12MP"),
    RAW_PLUS_JPEG("RAW + DNG", "DNG"),
    HIGH_RES("سريع", "HQ"),
    ULTRA_50MP("50MP QPD", "QPD"),
}

enum class TimerMode(val seconds: Int, val label: String) {
    OFF(0, "0"),
    T3S(3, "3s"),
    T10S(10, "10s"),
}

enum class VideoPipelineMode(val labelAr: String, val badge: String) {
    /**
     * Imagiq 1080 Zero-Copy GPU 4K60: hardware DMA-BUF SurfaceTexture directly into Mali-G720 ->
     * LOCKED 4K 60fps, bright, zero lag, live Filters / Apple Log / 3D .cube LUT + LIVE lens switch during recording!
     */
    GPU_LUT_LOG("GPU 4K60", "GPU"),

    /**
     * Direct Hardware Sensor -> MediaRecorder: TRUE Native 3840x2160 4K60 / 10-bit HLG (zero GPU overhead!).
     */
    DIRECT_4K_NATIVE("4K مباشر", "4K"),

    /**
     * Experimental full-sensor 4096x3072 Bayer RAW DirectLog (15-24fps heavy RAW path).
     */
    RAW_DIRECT_LOG("RAW Log", "RAW"),
}

enum class AspectRatioMode(
    val labelAr: String,
    val badge: String,
    val ratioW: Int,
    val ratioH: Int,
) {
    RATIO_4_3("4:3 Open-Gate كامل الحساس", "4:3 Open", 4, 3),
    RATIO_16_9("16:9 يوتيوب 4K", "16:9", 16, 9),
    RATIO_9_16("9:16 ريلز / تيك توك", "9:16", 9, 16),
    RATIO_239_1("2.39:1 سينما عريض", "2.39:1", 239, 100),
    RATIO_1_1("1:1 مربع", "1:1", 1, 1),
}

enum class VideoQualityPreset(val labelAr: String, val badge: String, val longEdge: Int) {
    UHD_4K("4K UHD / Open-Gate", "4K", 3840),
    QHD_27K("2.7K Cinema", "2.7K", 2560),
    FHD_1080("1080p FHD", "1080p", 1920),
    HD_720("720p HD", "720p", 1280),
}

enum class VideoFps(val fps: Int) {
    FPS_24(24),
    FPS_25(25),
    FPS_30(30),
    FPS_60(60),
}

enum class VideoBitrate(val mbps: Int) {
    M60(60),
    M100(100),
    M150(150),
    M200(200),
    M250(250),
}

enum class VideoEncoderType(val labelAr: String, val badge: String) {
    HEVC_H265("HEVC H.265", "H.265"),
    H264_AVC("H.264", "H.264"),
}

enum class ShutterAngle(val degrees: Int, val label: String) {
    ANGLE_45(45, "45°"),
    ANGLE_90(90, "90°"),
    ANGLE_180(180, "180°"),
    ANGLE_270(270, "270°"),
    ANGLE_360(360, "360°"),
}

enum class ZebraLevel(val threshold: Float, val label: String) {
    OFF(0f, "مغلق"),
    ZEBRA_85(0.85f, "85%"),
    ZEBRA_95(0.95f, "95%"),
    ZEBRA_100(0.99f, "100%"),
}

enum class FilterCategory(val labelAr: String) {
    PRO_LOOKS("كاميرات"),
    IPHONE("آيفون"),
    CINEMA("سينما"),
    LOG("LOG"),
}

enum class ColorPreset(
    val shaderId: Int,
    val nameAr: String,
    val shortName: String,
    val category: FilterCategory,
    val swatchHex1: Long,
    val swatchHex2: Long,
) {
    NATURAL(0, "طبيعي نقي", "Natural", FilterCategory.IPHONE, 0xFF3A3A3C, 0xFF8E8E93),
    IPHONE_VIBRANT(1, "آيفون حيوي", "Vibrant", FilterCategory.IPHONE, 0xFF2E86DE, 0xFFFF9F43),
    IPHONE_RICH_CONTRAST(2, "تباين غني", "Rich", FilterCategory.IPHONE, 0xFF1C1C1E, 0xFFD4A373),
    IPHONE_WARM_GOLD(3, "آيفون ذهبي", "Gold", FilterCategory.IPHONE, 0xFFD99B43, 0xFFF3C98B),
    IPHONE_COOL_CRISP(4, "آيفون بارد", "Cool", FilterCategory.IPHONE, 0xFF3B6978, 0xFF84A9AC),
    IPHONE_DRAMATIC_BW(5, "أبيض وأسود", "Mono", FilterCategory.IPHONE, 0xFF111111, 0xFFE5E5EA),

    LEICA_LOOK(15, "لايكا", "Leica", FilterCategory.PRO_LOOKS, 0xFF232629, 0xFFC49E72),
    ZEL_CINEMA(16, "ZEL سينما", "ZEL", FilterCategory.PRO_LOOKS, 0xFF143844, 0xFFD9A66C),
    IPHONE_PRO(17, "آيفون Pro", "iPhone", FilterCategory.PRO_LOOKS, 0xFF3E6C9E, 0xFFEAC28A),
    SONY_SCINETONE(18, "سوني Cine", "Sony", FilterCategory.PRO_LOOKS, 0xFF3B3F46, 0xFFD4A49A),

    TEAL_ORANGE(6, "تيل وأورانج", "Teal&Org", FilterCategory.CINEMA, 0xFF0F6B7A, 0xFFE07A38),
    KODAK_PORTRA(7, "كوداك بورترا", "Portra", FilterCategory.CINEMA, 0xFFC9976B, 0xFFF2D4B0),
    FUJI_CHROME(8, "فوجي كلاسيك", "Fuji", FilterCategory.CINEMA, 0xFF3D5A58, 0xFFB85D43),
    ARRI_ALEXA(9, "آري أليكسا", "ARRI 709", FilterCategory.CINEMA, 0xFF2A3B4C, 0xFFC5A880),
    MOODY_NOIR(10, "مودي نوار", "Noir", FilterCategory.CINEMA, 0xFF18222B, 0xFF5E7180),
    CYBER_NIGHT(11, "ليلي سينمائي", "Night", FilterCategory.CINEMA, 0xFF0A3D62, 0xFF9B3B85),

    APPLE_LOG(12, "Apple Log", "Apple Log", FilterCategory.LOG, 0xFF6B6F76, 0xFFA2A7B0),
    SONY_SLOG3(13, "S-Log3 Cine", "S-Log3", FilterCategory.LOG, 0xFF5D6268, 0xFF959BA3),
    FLAT_LOG(14, "DirectLog RAW", "DirectLog", FilterCategory.LOG, 0xFF72767C, 0xFFACB0B7),
}

data class CustomLutInfo(
    val name: String,
    val size: Int,
    val rgbBytes: ByteArray,
)

data class ColorGradeParams(
    val preset: ColorPreset = ColorPreset.NATURAL,
    val presetIntensity: Float = 0.85f,
    val videoNaturalProfile: Boolean = true, // Default true-to-life neutral video profile (counters MTK ISP over-saturation)
    val skinToneGuard: Boolean = false,
    val denoise: Float = 0.15f,          // Light edge-preserving bilateral denoise (preserves full micro-texture!)
    val sharpness: Float = 0.0f,         // Coring smart sharpness (0 by default so noise is NEVER amplified!)
    val tone: Float = 0.0f,
    val warmth: Float = 0.0f,
    val contrast: Float = 0.0f,
    val saturation: Float = 0.0f,
    val vibrance: Float = 0.0f,
    val shadows: Float = 0.0f,
    val highlights: Float = 0.0f,
    val grain: Float = 0.0f,
    val vignette: Float = 0.0f,
    val lutIntensity: Float = 0.85f,
    val activeLutName: String? = null,
    val displayLutOnly: Boolean = false,
    val focusPeaking: Boolean = false,
    val zebraLevel: ZebraLevel = ZebraLevel.OFF,
    val falseColor: Boolean = false,
) {
    fun isPureNeutral(): Boolean =
        preset == ColorPreset.NATURAL &&
            activeLutName == null &&
            !skinToneGuard &&
            denoise < 0.02f &&
            sharpness < 0.02f &&
            kotlin.math.abs(tone) < 0.01f &&
            kotlin.math.abs(warmth) < 0.01f &&
            kotlin.math.abs(contrast) < 0.01f &&
            kotlin.math.abs(saturation) < 0.01f &&
            kotlin.math.abs(vibrance) < 0.01f &&
            kotlin.math.abs(shadows) < 0.01f &&
            kotlin.math.abs(highlights) < 0.01f &&
            grain < 0.01f &&
            vignette < 0.01f
}

data class ManualCameraControls(
    val autoExposure: Boolean = true,
    val iso: Int = 100,
    val shutterSpeedNs: Long = 16_666_666L,
    val shutterAngle: ShutterAngle = ShutterAngle.ANGLE_180,
    val useShutterAngle: Boolean = true,
    val evCompensation: Int = 0,
    val autoFocus: Boolean = true,
    val focusDistance: Float = 0f,
    val wbAuto: Boolean = true,
    val wbKelvin: Int = 5500,
    val flashTorch: Boolean = false,
    val oisEnabled: Boolean = true,
    val hdr10BitDirect: Boolean = false,
    val proUnprocessedMic: Boolean = true,
    val showGrid: Boolean = true,
    val showLevel: Boolean = true,
    val showHistogram: Boolean = false,
    val showBlackmagicBar: Boolean = false,
    val zoomRatio: Float = 1.0f,
    val rawBurstFrames: Int = DEFAULT_RAW_BURST_FRAMES,
    val cameraSoundsEnabled: Boolean = true,
    val hdrPlusEnhanced: Boolean = true,
) {
    companion object {
        const val MIN_RAW_BURST_FRAMES = 2
        const val MAX_RAW_BURST_FRAMES = 30
        const val DEFAULT_RAW_BURST_FRAMES = 15
    }
}

data class LiveTelemetry(
    val iso: Int = 0,
    val exposureNs: Long = 0L,
    val rollDeg: Float = 0f,
    val histogramBins: FloatArray = FloatArray(32),
    val clippedHighlightsPct: Float = 0f,
    val audioDbLevel: Float = -60f,
    val freeStorageGb: Float = 0f,
    val actualStreamSizeLabel: String = "—",
)

object FormatUtils {
    fun formatShutter(ns: Long): String {
        if (ns <= 0L) return "AUTO"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.4) "%.1fs".format(sec)
        else "1/${(1.0 / sec).toInt().coerceAtLeast(1)}s"
    }

    fun formatTimecode(totalSeconds: Int): String {
        val hrs = totalSeconds / 3600
        val mins = (totalSeconds % 3600) / 60
        val secs = totalSeconds % 60
        return "%02d:%02d:%02d".format(hrs, mins, secs)
    }

    fun estimateRemainingMinutes(freeGb: Float, bitrateMbps: Int): Int {
        if (freeGb <= 0.1f || bitrateMbps <= 0) return 0
        return ((freeGb * 8192f) / bitrateMbps / 60f).toInt().coerceAtLeast(0)
    }

    fun computeVideoDimensions(quality: VideoQualityPreset, ratio: AspectRatioMode): Size {
        val longEdge = quality.longEdge
        var rawW: Double
        var rawH: Double
        if (ratio.ratioW >= ratio.ratioH) {
            rawW = longEdge.toDouble()
            rawH = longEdge.toDouble() * ratio.ratioH / ratio.ratioW
        } else {
            rawH = longEdge.toDouble()
            rawW = longEdge.toDouble() * ratio.ratioW / ratio.ratioH
        }
        // Stay strictly within H.265/HEVC Level 5.1 hardware encoder ceiling (<= 8.85MP; e.g. 4:3 Open-Gate -> 2880x2160)
        val maxPixels = 8_847_360.0
        val area = rawW * rawH
        if (area > maxPixels) {
            val scale = kotlin.math.sqrt(maxPixels / area)
            rawW *= scale
            rawH *= scale
        }
        val alignedW = (((rawW.toInt() + 8) / 16) * 16).coerceAtLeast(256)
        val alignedH = (((rawH.toInt() + 8) / 16) * 16).coerceAtLeast(256)
        return Size(alignedW, alignedH)
    }
}
