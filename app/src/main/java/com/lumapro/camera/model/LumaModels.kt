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
    PORTRAIT("بورتريه", false),
    ULTRA_50MP("50MP", false),
    NIGHT_MFNR("ليلي", false),
    LONG_EXPOSURE("تعريض", false),
}

enum class PortraitEngineMode(val labelAr: String, val badge: String) {
    CAMERA2_BOKEH_EXT("امتداد BOKEH", "BOKEH Ext"),
    VSDOF_ID4_STEREO("ستيريو ID=4", "ID=4 VSDOF"),
    XIAOMI_MIBOKEH_TAGS("عزل شاومي", "MiBokeh"),
}

enum class PortraitBokehShape(val halCode: Int, val labelAr: String, val badge: String) {
    CIRCLE(0, "دائري", "Circle"),
    CAT_EYE(1, "عين القطة", "Cat-Eye"),
    SWIRLY(2, "دائري متموج", "Swirly"),
    SOFT(3, "ناعم", "Soft"),
    STUDIO(4, "استوديو", "Studio"),
}

enum class PortraitLightingMode(val halCode: Int, val labelAr: String, val badge: String) {
    NATURAL(0, "طبيعي", "Natural"),
    STUDIO(1, "استوديو", "Studio"),
    CONTOUR(2, "كونتور", "Contour"),
    STAGE(3, "مسرح", "Stage"),
    HIGH_KEY_MONO(4, "أحادي ساطع", "Hi-Key"),
}

enum class PhotoCaptureFormat(val labelAr: String, val badge: String) {
    XYDRI_SUPER_RES("50MP Sabre", "50MP"),
    XYDRI_RAW_HDR("12MP Sabre", "12MP"),
    RAW_PLUS_JPEG("RAW + DNG", "DNG"),
    PURE_ZERO("خام نقي (Zero)", "Zero"),
    NATIVE_HDR_EXT("HDR Ext (id=3)", "HDR Ext"),
    NATIVE_ISP_SR("ISP SR / MIVI2", "ISP SR"),
    HIGH_RES("سريع", "HQ"),
    ULTRA_50MP("50MP QPD", "QPD"),
}

enum class HdrMode(val labelAr: String, val badge: String) {
    OFF("إيقاف HDR", "HDR OFF"),
    HDR("HDR سريع", "HDR"),
    HDR_PLUS("HDR+", "HDR+"),
    HDR_PLUS_ENHANCED("HDR+ محسن", "HDR++"),
}

enum class CaptureStage {
    IDLE,
    HOLD_STILL,
    PROCESSING,
}

enum class SceneSuggestionType(
    val id: String,
    val titleAr: String,
    val actionAr: String,
    val badge: String,
) {
    PERSON_PORTRAIT("portrait", "وجه / شخص", "بورتريه", "Portrait"),
    MOON("moon", "قمر", "وضع القمر", "Moon"),
    FOOD("food", "طعام", "ألوان الطعام", "Food"),
    FOLIAGE("foliage", "أشجار وطبيعة", "أخضر طبيعي", "Foliage"),
    WATER("water", "ماء / جريان", "تعريض حريري", "Water"),
    LANDSCAPE("landscape", "منظر طبيعي", "HDR+ مناظر", "Landscape"),
    ULTRAWIDE("ultrawide", "مشهد واسع", "عدسة 0.6x", "0.6x UW"),
    NIGHT("night", "إضاءة منخفضة", "الوضع الليلي", "Night"),
    DOCUMENT("document", "مستند / نص", "نص واضح", "Doc"),
    FIREWORKS("fireworks", "ألعاب نارية", "تعريض 1s", "Fireworks"),
    BACKLIT("backlit", "إضاءة خلفية", "HDR++ للوجه", "Backlit"),
}

data class AiSceneSuggestion(
    val type: SceneSuggestionType,
    val confidence: Float,
    val source: String, // "ASD-HAL" or "On-Device"
    val detailAr: String,
)

data class SceneFrameMetrics(
    val avgLuma: Float = 0.5f,
    val darkRatio: Float = 0f,
    val brightRatio: Float = 0f,
    val clippedRatio: Float = 0f,
    val greenFoliageRatio: Float = 0f,
    val warmFoodRatio: Float = 0f,
    val skyBlueTopRatio: Float = 0f,
    val waterCyanBottomRatio: Float = 0f,
    val whitePaperRatio: Float = 0f,
    val centerBrightSpotRatio: Float = 0f,
    val vividNightSparksRatio: Float = 0f,
    val highContrastTextRatio: Float = 0f,
)

enum class NightModeSetting(val labelAr: String, val badge: String) {
    OFF("مغلق", "Off"),
    AUTO("تلقائي", "Auto"),
    MAX("أقصى ليلي", "Max"),
}

enum class LongExposureDuration(val seconds: Int, val label: String, val targetFrames: Int) {
    S1(1, "1s", 8),
    S2(2, "2s", 14),
    S4(4, "4s", 22),
    S8(8, "8s", 32),
}

enum class PhotographicStylePalette(
    val labelAr: String,
    val shortName: String,
    val tone: Float,
    val color: Float,
    val warmth: Float,
) {
    STANDARD("قياسي", "Natural", 0f, 0f, 0f),
    BRIGHT("مشرق", "Bright", 0.42f, 0.08f, 0.05f),
    COZY("دافئ مريح", "Cozy", 0.10f, 0.12f, 0.28f),
    DRAMATIC("درامي", "Dramatic", -0.52f, -0.10f, 0f),
    RICH_CONTRAST("تباين غني", "Rich", -0.34f, 0.18f, 0.04f),
    VIBRANT("حيوي", "Vibrant", 0.06f, 0.48f, 0.02f),
    WARM("ذهبي دافئ", "Warm", 0.04f, 0.14f, 0.36f),
    COOL("بارد نقي", "Cool", -0.06f, 0.08f, -0.32f),
    STARK_BW("أحادي حاد", "Stark B&W", -0.40f, -1.0f, 0f),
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
    FPS_120(120),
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

enum class CinemaScopeMode(val labelAr: String, val badge: String) {
    OFF("مغلق", "OFF"),
    HISTOGRAM("هيستوغرام", "HIST"),
    RGB_PARADE("ألوان RGB", "RGB"),
    WAVEFORM("موجة IRE", "WAVE"),
}

enum class FilterCategory(val labelAr: String) {
    PRO_LOOKS("لايكا وأفلام"),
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
    val assetLutPath: String? = null,
    val defaultVignette: Float = 0f,
    val defaultGrain: Float = 0f,
    val defaultHalation: Float = 0f,
    val opticalSharpnessScale: Float = 1.0f,
) {
    NATURAL(0, "طبيعي نقي", "Natural", FilterCategory.IPHONE, 0xFF3A3A3C, 0xFF8E8E93),
    IPHONE_VIBRANT(1, "آيفون حيوي", "Vibrant", FilterCategory.IPHONE, 0xFF2E86DE, 0xFFFF9F43),
    IPHONE_RICH_CONTRAST(2, "تباين غني", "Rich", FilterCategory.IPHONE, 0xFF1C1C1E, 0xFFD4A373),
    IPHONE_WARM_GOLD(3, "آيفون ذهبي", "Gold", FilterCategory.IPHONE, 0xFFD99B43, 0xFFF3C98B),
    IPHONE_COOL_CRISP(4, "آيفون بارد", "Cool", FilterCategory.IPHONE, 0xFF3B6978, 0xFF84A9AC),
    IPHONE_DRAMATIC_BW(5, "أبيض وأسود", "Mono", FilterCategory.IPHONE, 0xFF111111, 0xFFE5E5EA),

    // True Baked 33x33x33 3D LUT Optical Film & Camera Presets (14 Authentic Looks!)
    LEICA_LOOK(
        15, "لايكا أصلي", "Leica Auth", FilterCategory.PRO_LOOKS, 0xFF1C1E22, 0xFFC49E72,
        assetLutPath = "luts/leica_authentic.cube",
        defaultVignette = 0.42f, defaultGrain = 0.06f, defaultHalation = 0.12f, opticalSharpnessScale = 0.80f,
    ),
    LEICA_VIBRANT(
        19, "لايكا حيوي", "Leica Vib", FilterCategory.PRO_LOOKS, 0xFF253754, 0xFFD86C4A,
        assetLutPath = "luts/leica_vibrant.cube",
        defaultVignette = 0.24f, defaultGrain = 0.0f, defaultHalation = 0.06f, opticalSharpnessScale = 0.94f,
    ),
    LEICA_BW_NATURAL(
        20, "لايكا BW طبيعي", "Leica BW", FilterCategory.PRO_LOOKS, 0xFF1A1A1D, 0xFFD0D0D6,
        assetLutPath = "luts/leica_bw_natural.cube",
        defaultVignette = 0.32f, defaultGrain = 0.14f, defaultHalation = 0.08f, opticalSharpnessScale = 0.88f,
    ),
    LEICA_BW_HC(
        21, "لايكا BW حاد", "BW HC", FilterCategory.PRO_LOOKS, 0xFF0A0A0C, 0xFFF2F2F7,
        assetLutPath = "luts/leica_bw_hc.cube",
        defaultVignette = 0.40f, defaultGrain = 0.20f, defaultHalation = 0.06f, opticalSharpnessScale = 0.92f,
    ),
    XIAOMI_VIVID(
        22, "شاومي حيوي", "Mi Vivid", FilterCategory.PRO_LOOKS, 0xFF1E6CE0, 0xFFFF7A3B,
        assetLutPath = "luts/xiaomi_vivid.cube",
        defaultVignette = 0.14f, defaultGrain = 0.0f, defaultHalation = 0.04f, opticalSharpnessScale = 1.0f,
    ),
    XIAOMI_GOLD_VIBES(
        23, "ذهبي شاومي", "Gold Vibes", FilterCategory.PRO_LOOKS, 0xFF6B421D, 0xFFF4C067,
        assetLutPath = "luts/xiaomi_gold_vibes.cube",
        defaultVignette = 0.28f, defaultGrain = 0.08f, defaultHalation = 0.18f, opticalSharpnessScale = 0.88f,
    ),
    ZEL_CINEMA(
        16, "ZEL / زايس", "ZEL", FilterCategory.PRO_LOOKS, 0xFF143844, 0xFFD9A66C,
        assetLutPath = "luts/zel_zeiss.cube",
        defaultVignette = 0.26f, defaultGrain = 0.04f, defaultHalation = 0.08f, opticalSharpnessScale = 0.95f,
    ),
    IPHONE_PRO(
        17, "آيفون Pro", "iPhone", FilterCategory.PRO_LOOKS, 0xFF3E6C9E, 0xFFEAC28A,
        assetLutPath = "luts/iphone_pro.cube",
        defaultVignette = 0.0f, defaultGrain = 0.0f, defaultHalation = 0.0f, opticalSharpnessScale = 0.98f,
    ),
    SONY_SCINETONE(
        18, "سوني S-Cine", "Sony", FilterCategory.PRO_LOOKS, 0xFF3B3F46, 0xFFD4A49A,
        assetLutPath = "luts/sony_scinetone.cube",
        defaultVignette = 0.10f, defaultGrain = 0.03f, defaultHalation = 0.10f, opticalSharpnessScale = 0.90f,
    ),

    KODAK_PORTRA(
        7, "كوداك بورترا", "Portra", FilterCategory.CINEMA, 0xFFC9976B, 0xFFF2D4B0,
        assetLutPath = "luts/kodak_portra.cube",
        defaultVignette = 0.18f, defaultGrain = 0.16f, defaultHalation = 0.16f, opticalSharpnessScale = 0.86f,
    ),
    FUJI_CHROME(
        8, "فوجي كلاسيك", "Fuji", FilterCategory.CINEMA, 0xFF3D5A58, 0xFFB85D43,
        assetLutPath = "luts/fuji_chrome.cube",
        defaultVignette = 0.22f, defaultGrain = 0.12f, defaultHalation = 0.08f, opticalSharpnessScale = 0.90f,
    ),
    CLASSIC_NEG(
        24, "كلاسيك نيجاتيف", "Classic Neg", FilterCategory.CINEMA, 0xFF2B4A52, 0xFFC84E42,
        assetLutPath = "luts/classic_neg.cube",
        defaultVignette = 0.26f, defaultGrain = 0.16f, defaultHalation = 0.12f, opticalSharpnessScale = 0.88f,
    ),
    STREET_FILM(
        25, "فيلم الشارع", "Street", FilterCategory.CINEMA, 0xFF1F242B, 0xFFD44C3E,
        assetLutPath = "luts/street_film.cube",
        defaultVignette = 0.36f, defaultGrain = 0.18f, defaultHalation = 0.10f, opticalSharpnessScale = 0.92f,
    ),
    TEAL_ORANGE(
        6, "تيل وأورانج", "Teal&Org", FilterCategory.CINEMA, 0xFF0F6B7A, 0xFFE07A38,
        assetLutPath = "luts/teal_orange.cube",
        defaultVignette = 0.24f, defaultGrain = 0.06f, defaultHalation = 0.14f, opticalSharpnessScale = 0.92f,
    ),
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
    val presetIntensity: Float = 0.90f,
    val videoNaturalProfile: Boolean = true, // Default true-to-life neutral video profile (counters MTK ISP over-saturation)
    val skinToneGuard: Boolean = false,
    val stylePalette: PhotographicStylePalette = PhotographicStylePalette.STANDARD,
    val styleTone: Float = 0.0f,         // -1.0 (Deep Moody) .. +1.0 (Airy Bright) — 2D Pad Y axis
    val styleColor: Float = 0.0f,        // -1.0 (Muted/Mono) .. +1.0 (Vivid) — 2D Pad X axis (skin-tone protected!)
    val denoise: Float = 0.15f,          // Light edge-preserving bilateral denoise (preserves full micro-texture!)
    val sharpness: Float = 0.0f,         // Coring smart sharpness (0 by default so noise is NEVER amplified!)
    val tone: Float = 0.0f,
    val warmth: Float = 0.0f,
    val contrast: Float = 0.0f,
    val saturation: Float = 0.0f,
    val vibrance: Float = 0.0f,
    val shadows: Float = 0.0f,
    val highlights: Float = 0.0f,
    val grain: Float = 0.0f,             // Fine organic silver-halide film grain (0 on Natural!)
    val vignette: Float = 0.0f,          // Optical cos^4 Leica-style corner vignette (0 on Natural!)
    val halation: Float = 0.0f,          // Soft warm optical highlight halation/bloom (0 on Natural!)
    val skinSmoothFallback: Float = 0.0f, // Lightweight pure-GLSL/Vulkan bilateral fallback (0 by default; active ONLY if vendor beauty is ignored!)
    val lutIntensity: Float = 0.85f,
    val activeLutName: String? = null,
    val displayLutOnly: Boolean = false,
    val logRec709Preview: Boolean = true, // Live Log -> Rec.709 monitoring assist on viewfinder ONLY (MP4 stays pure Log!)
    val focusPeaking: Boolean = false,
    val zebraLevel: ZebraLevel = ZebraLevel.OFF,
    val falseColor: Boolean = false,
) {
    fun isPureNeutral(): Boolean =
        preset == ColorPreset.NATURAL &&
            activeLutName == null &&
            !skinToneGuard &&
            kotlin.math.abs(styleTone) < 0.01f &&
            kotlin.math.abs(styleColor) < 0.01f &&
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
            vignette < 0.01f &&
            halation < 0.01f &&
            skinSmoothFallback < 0.01f
}

enum class GridStyle(val labelAr: String, val badge: String) {
    OFF("مغلق", "Off"),
    THIRDS("أثلاث 3×3", "3×3"),
    GOLDEN("نسبة ذهبية", "φ"),
    DIAGONAL("قطري", "╳"),
    SQUARE("مربع 1:1", "1:1"),
}

enum class AntibandingMode(val labelAr: String, val badge: String) {
    AUTO("تلقائي", "Auto"),
    HZ_50("50Hz (العراق/أوروبا)", "50Hz"),
    HZ_60("60Hz (أمريكا)", "60Hz"),
}

enum class VolumeKeyAction(val labelAr: String, val badge: String) {
    SHUTTER("التقاط صورة / فيديو", "التقاط"),
    BURST("تتابع سريع", "تتابع"),
    ZOOM("تكبير / تصغير", "زوم"),
    EV("تعديل التعريض EV", "EV"),
}

enum class TopBarTool(val id: String, val labelAr: String, val shortLabel: String) {
    FLASH("flash", "الفلاش", "Flash"),
    HDR_OR_LOOK("hdr_look", "HDR+ / لون الفيديو", "HDR+/Look"),
    ULTRA_HDR("uhdr", "Ultra HDR (JPEG_R)", "UHDR"),
    AWB("awb", "توازن الأبيض AWB", "AWB"),
    FOCUS("focus", "الفوكس اليدوي F", "F"),
    ZSL("zsl", "ZSL استباقي 20fps", "ZSL"),
    MOTION_PHOTO("motion", "صورة متحركة", "Live"),
    GRID("grid", "الشبكة", "Grid"),
    TIMER("timer", "المؤقت", "Timer");

    companion object {
        val DEFAULT_ORDER: List<TopBarTool> = listOf(FLASH, HDR_OR_LOOK, AWB, FOCUS, TIMER)
        fun fromId(id: String): TopBarTool? = entries.firstOrNull { it.id == id }
    }
}

data class CustomCameraPreset(
    val slotId: Int, // 1=C1, 2=C2, 3=C3
    val name: String,
    val mode: CameraMode,
    val photoFormat: PhotoCaptureFormat,
    val zoomRatio: Float,
    val useUltrawide: Boolean = false,
    val preset: ColorPreset = ColorPreset.NATURAL,
    val presetIntensity: Float = 0.90f,
    val videoNaturalProfile: Boolean = true,
    val evCompensation: Int = 0,
    val hdrPlusEnhanced: Boolean = true,
    val rawBurstFrames: Int = ManualCameraControls.DEFAULT_RAW_BURST_FRAMES,
    val videoQuality: VideoQualityPreset = VideoQualityPreset.UHD_4K,
    val videoFps: VideoFps = VideoFps.FPS_60,
) {
    companion object {
        fun defaults(): List<CustomCameraPreset> = listOf(
            CustomCameraPreset(
                slotId = 1,
                name = "Street 35mm",
                mode = CameraMode.PHOTO,
                photoFormat = PhotoCaptureFormat.XYDRI_SUPER_RES,
                zoomRatio = 1.46f, // 35mm eq on 24mm main
                preset = ColorPreset.LEICA_LOOK,
                presetIntensity = 0.92f,
                evCompensation = -1,
                hdrPlusEnhanced = true,
                rawBurstFrames = 15,
            ),
            CustomCameraPreset(
                slotId = 2,
                name = "Night Pro",
                mode = CameraMode.NIGHT_MFNR,
                photoFormat = PhotoCaptureFormat.XYDRI_RAW_HDR,
                zoomRatio = 1.0f,
                preset = ColorPreset.NATURAL,
                evCompensation = 0,
                hdrPlusEnhanced = true,
                rawBurstFrames = 20,
            ),
            CustomCameraPreset(
                slotId = 3,
                name = "4K24 Cine",
                mode = CameraMode.VIDEO,
                photoFormat = PhotoCaptureFormat.XYDRI_SUPER_RES,
                zoomRatio = 1.0f,
                preset = ColorPreset.NATURAL,
                videoNaturalProfile = true,
                videoQuality = VideoQualityPreset.UHD_4K,
                videoFps = VideoFps.FPS_24,
            ),
        )
    }
}

data class PreserveSettingsConfig(
    val preserveMode: Boolean = true,
    val preserveExposure: Boolean = false,
    val preserveStyleAndLut: Boolean = true,
    val preserveProControls: Boolean = false,
    val preserveVideoNatural: Boolean = true,
)

data class ShotQueueStatus(
    val capturingCount: Int = 0,
    val developingCount: Int = 0,
    val thermalThrottleNote: String? = null,
) {
    val totalInFlight: Int get() = capturingCount + developingCount
    val isBusy: Boolean get() = totalInFlight > 0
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
    val aeAfLocked: Boolean = false,
    val wbAuto: Boolean = true,
    val wbKelvin: Int = 5500,
    val wbTint: Float = 0f, // -1f (Green) .. +1f (Magenta)
    val flashTorch: Boolean = false,
    val oisEnabled: Boolean = true,
    val videoEisEnabled: Boolean = false, // Opt-in EIS (OFF by default so 1x Video keeps full 24mm FOV with OIS!)
    val hdr10BitDirect: Boolean = false,
    val proUnprocessedMic: Boolean = true,
    val audioWindFilterEnabled: Boolean = false, // 120Hz High-Pass Wind-Noise Filter (HPF)
    val showGrid: Boolean = true,
    val gridStyle: GridStyle = GridStyle.THIRDS,
    val showLevel: Boolean = true,
    val showHistogram: Boolean = false,
    val scopeMode: CinemaScopeMode = CinemaScopeMode.OFF,
    val showBlackmagicBar: Boolean = false,
    val viewOutsideFrame: Boolean = true,
    val showDebugTelemetry: Boolean = false,
    val antibanding: AntibandingMode = AntibandingMode.AUTO,
    val volumeKeyAction: VolumeKeyAction = VolumeKeyAction.SHUTTER,
    val zslPreBufferEnabled: Boolean = false,
    val ultraHdrEnabled: Boolean = true,
    val mergedMultiFrameDng: Boolean = true,
    val faceAwareMetering: Boolean = true,
    val nightModeSetting: NightModeSetting = NightModeSetting.AUTO,
    val longExposureDuration: LongExposureDuration = LongExposureDuration.S2,
    val motionPhotoEnabled: Boolean = false,
    val cameraFrameEnabled: Boolean = false,
    val cameraFrameSignature: String = "POCO X7 Pro · LumaPro",
    val aiSceneAdvisorEnabled: Boolean = true,
    val lightFastUiEnabled: Boolean = false,
    val hdrMode: HdrMode = HdrMode.HDR_PLUS,
    val zoomRatio: Float = 1.0f,
    val rawBurstFrames: Int = DEFAULT_RAW_BURST_FRAMES,
    val cameraSoundsEnabled: Boolean = true,
    val hdrPlusEnhanced: Boolean = true,
    // Phase 5C — 100% Built-in rodin Native HAL Features (Zero bundled ML models!)
    val portraitEngine: PortraitEngineMode = PortraitEngineMode.CAMERA2_BOKEH_EXT,
    val portraitApertureF: Float = 2.0f, // f/1.0 .. f/16.0 -> maps to doflevel 15..0 & fNumberApplied (hidden on fixed BOKEH Ext!)
    val portraitBokehShape: PortraitBokehShape = PortraitBokehShape.CIRCLE,
    val portraitBokehBrightness: Int = 50, // 0..100
    val portraitLighting: PortraitLightingMode = PortraitLightingMode.NATURAL,
    val videoBokehEnabled: Boolean = false, // Probes ID=4 vsdofFeatureRecordMode=1 + videoBokehRear/FrontEnabled
    val objectTrackingEnabled: Boolean = false, // Probes MTK trackingafMode + Xiaomi objectTrackingConfig
    val eyeTrackingEnabled: Boolean = false, // Probes Xiaomi objectTrackingConfig.eyeEnable + EyePosition
    val skinSmoothLevel: Int = 0, // 0..100 (STRICTLY OFF by default, Portrait-only!)
    val videoAinrEnabled: Boolean = false, // Probes com.mediatek.videoainrfeature.videoAinrModes [0,1]
    val ultraWideLdcEnabled: Boolean = true, // Probes xiaomi.distortion.ultraWideDistortionLevel on 0.6x
    val nativeSdkUnlockFlags: Boolean = false, // Optional com.xiaomi.camera.sdk.enabled / mivi2.miui3rd test toggle
) {
    companion object {
        const val MIN_RAW_BURST_FRAMES = 2
        const val MAX_RAW_BURST_FRAMES = 32
        const val DEFAULT_RAW_BURST_FRAMES = 15
    }
}

data class LiveTelemetry(
    val iso: Int = 0,
    val exposureNs: Long = 0L,
    val rollDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val isTripodStable: Boolean = false,
    val thermalStatus: Int = 0,
    val histogramSource: String = "PBO",
    val histogramBins: FloatArray = FloatArray(32),
    val rgbParadeBins: FloatArray = FloatArray(48), // 16 R + 16 G + 16 B normalized parade bins
    val waveformGrid: ByteArray = ByteArray(32 * 16), // 32 cols x 16 IRE vertical buckets (0..255 density)
    val clippedHighlightsPct: Float = 0f,
    val audioDbLevel: Float = -60f,
    val audioDbLeft: Float = -60f,
    val audioDbRight: Float = -60f,
    val freeStorageGb: Float = 0f,
    val actualStreamSizeLabel: String = "—",
    val detectedFaceCount: Int = 0,
    val autoNightRecommended: Boolean = false,
    val zslBufferedFrames: Int = 0,
    val captureStage: CaptureStage = CaptureStage.IDLE,
    val captureFramesCollected: Int = 0,
    val captureFramesTarget: Int = 0,
    val vendorProbeLiveSummary: String = "",
    val lensDirtyDetected: Boolean = false,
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
