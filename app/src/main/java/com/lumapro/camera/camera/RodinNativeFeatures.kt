package com.lumapro.camera.camera

import android.graphics.RectF
import java.util.concurrent.ConcurrentHashMap

/**
 * Honest live runtime status for each built-in rodin (POCO X7 Pro / Dimensity 8400-Ultra / MIVI2)
 * native HAL feature, Camera2 Extension, and APU .dla tracker.
 *
 * Never fakes support: strictly distinguishes between:
 * - WORKING_ACTIVE: Extension/VSDOF configured cleanly OR TotalCaptureResult returned real live data
 * - DORMANT_IGNORED: Key exists in HAL characteristics and was sent, but result returned null/0 (ROM gated)
 * - BLOCKED_OR_FAILED: HAL rejected configuration, threw error, or returned stereo/cal warning
 * - NOT_TESTED: Feature has not yet been activated in the current session
 */
enum class NativeFeatureVerdict(val badge: String, val labelAr: String) {
    WORKING_ACTIVE("ACTIVE", "يعمل فعلياً"),
    DORMANT_IGNORED("IGNORED", "مهمَل من الروم"),
    BLOCKED_OR_FAILED("BLOCKED", "محجوب / فشل"),
    NOT_TESTED("IDLE", "لم يُختبر بعد"),
}

enum class RodinFeatureId(val title: String, val titleAr: String, val keysHint: String) {
    BOKEH_EXT("BOKEH Ext (id=2)", "امتداد البورتريه BOKEH", "CameraExtensionSession.EXTENSION_BOKEH"),
    HDR_EXT("HDR Ext (id=3)", "امتداد HDR الأصلي", "CameraExtensionSession.EXTENSION_HDR"),
    VSDOF_ID4("ID=4 VSDOF Stereo", "عمق ستيريو ID=4 VSDOF", "vsdofFeaturePreviewMode · doflevel · dualcal"),
    MIBOKEH_RELIGHT("MiBokeh / Relight", "عزل وإضاءة شاومي", "mibokehEnable · fNumber · portrait.lighting · ai.segment"),
    NATIVE_ASD("Native ASD Scene", "كشف المشهد الأصلي ASD", "xiaomi.ai.asd.* · misd.* · mtk asdresult"),
    LENS_DIRTY("Lens Smudge (ADD)", "تنبيه اتساخ العدسة", "xiaomi.ai.add.lensDirtyDetected"),
    APU_TRACKING_AF("APU TrackingAF", "تتبع الأجسام APU", "trackingafMode · objectTrackingConfig · ResultROI"),
    APU_EYE_TRACK("APU Eye Track", "تتبع العين APU", "objectTrackingConfig.eyeEnable · EyePosition"),
    NATIVE_BEAUTY("Native Beauty", "تنعيم البشرة الأصلي", "skinSmoothRatio · beautyMode · protraitrepair"),
    ISP_SR_AIUR("ISP SR / AIUR", "دقة ISP/MIVI2 الفائقة", "superResolution · hdr.sr · quad.raw.sr · aiur"),
    VIDEO_AINR("Video AINR", "تقليل ضوضاء الفيديو AINR", "com.mediatek.videoainrfeature.videoAinrModes"),
    ULTRAWIDE_LDC("UltraWide LDC", "تصحيح تشوه الواسعة", "xiaomi.distortion.ultraWideDistortionLevel"),
    VIDEO_LOG("Video Log", "وضع Log الأصلي", "xiaomi.pro.video.log.enabled"),
    ISP_HISTOGRAM_RGB("ISP Histogram RGB", "رسم بياني هاردوير", "xiaomi.histogram.stats.rgb"),
    SDK_MIVI2("SDK / MIVI2 Flags", "أعلام MIVI2 للطرف الثالث", "camera.sdk.enabled · mivi2.miui3rd"),
}

data class RodinFeatureStatus(
    val id: RodinFeatureId,
    val verdict: NativeFeatureVerdict = NativeFeatureVerdict.NOT_TESTED,
    val detail: String = "انتظر التفعيل...",
    val updatedAtMs: Long = 0L,
)

data class LiveTrackingOverlay(
    val objectBoxNorm: RectF? = null,
    val eyePointNorm: Pair<Float, Float>? = null,
    val source: String = "",
    val noObject: Boolean = false,
)

object RodinNativeFeatureRegistry {
    private val map = ConcurrentHashMap<RodinFeatureId, RodinFeatureStatus>().apply {
        RodinFeatureId.entries.forEach { id ->
            put(id, RodinFeatureStatus(id = id))
        }
    }

    fun update(id: RodinFeatureId, verdict: NativeFeatureVerdict, detail: String) {
        map[id] = RodinFeatureStatus(
            id = id,
            verdict = verdict,
            detail = detail,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    fun get(id: RodinFeatureId): RodinFeatureStatus = map[id] ?: RodinFeatureStatus(id)

    fun snapshotList(): List<RodinFeatureStatus> = RodinFeatureId.entries.map { get(it) }

    fun isWorking(id: RodinFeatureId): Boolean = get(id).verdict == NativeFeatureVerdict.WORKING_ACTIVE

    fun buildReportSection(): String = buildString {
        appendLine("---------------------------------------------------------------------")
        appendLine("Phase 5C — Native rodin Features Live Verification Matrix (Honest Status)")
        appendLine("---------------------------------------------------------------------")
        for (st in snapshotList()) {
            appendLine(
                "  %-19s | %-8s | %s".format(
                    st.id.title,
                    st.verdict.badge,
                    st.detail,
                )
            )
        }
    }
}
