package com.lumapro.camera.camera

import com.lumapro.camera.model.AiSceneSuggestion
import com.lumapro.camera.model.CameraMode
import com.lumapro.camera.model.SceneFrameMetrics
import com.lumapro.camera.model.SceneSuggestionType

/**
 * Lightweight Hybrid On-Device AI Scene Advisor (Phase 5B):
 * - Probes rodin's native Xiaomi / MediaTek ASD scene tags first (`xiaomi.ai.asd.*`, `asdresult`, `STATISTICS_FACES`)
 * - Falls back seamlessly to zero-cost 64x48 PBO color/contrast/exposure scene classification when HAL ASD tags are null
 * - Applies temporal hysteresis (must hold stable >= 1.2s) and dismiss cooldown (30s per scene) so pills never flicker
 * - Strictly ONE-TAP suggestion only: NEVER auto-switches modes or overrides user settings!
 */
class AiSceneAdvisor {

    data class HalSceneSignals(
        val faceCount: Int = 0,
        val iso: Int = 100,
        val exposureNs: Long = 16_000_000L,
        val focusDiopters: Float = 0f,
        val zoomRatio: Float = 1f,
        val asdSceneCode: Int = 0,
        val asdSceneApplied: Int = 0,
        val asdMoonDetected: Boolean = false,
        val asdDocumentDetected: Boolean = false,
        val asdFireworksDetected: Boolean = false,
        val asdIndoorDetected: Boolean = false,
        val misdNonSemanticScene: Int = 0,
        val misdStateScene: Int = 0,
        val misdSuperNightMode: Int = 0,
        val misdUltraWideRecommended: Boolean = false,
        val mtkAsdSceneCode: Int = 0,
        val lensDirtyDetected: Boolean = false,
    )

    private var candidateType: SceneSuggestionType? = null
    private var candidateSinceMs: Long = 0L
    private var activeSuggestion: AiSceneSuggestion? = null
    private val dismissedUntilMs = mutableMapOf<SceneSuggestionType, Long>()
    private val appliedUntilMs = mutableMapOf<SceneSuggestionType, Long>()

    @Volatile
    private var latestMetrics: SceneFrameMetrics = SceneFrameMetrics()

    fun updateFrameMetrics(metrics: SceneFrameMetrics) {
        latestMetrics = metrics
    }

    fun dismiss(type: SceneSuggestionType, cooldownMs: Long = 35_000L) {
        dismissedUntilMs[type] = System.currentTimeMillis() + cooldownMs
        if (activeSuggestion?.type == type) {
            activeSuggestion = null
        }
    }

    fun markApplied(type: SceneSuggestionType, cooldownMs: Long = 45_000L) {
        appliedUntilMs[type] = System.currentTimeMillis() + cooldownMs
        if (activeSuggestion?.type == type) {
            activeSuggestion = null
        }
    }

    fun reset() {
        candidateType = null
        candidateSinceMs = 0L
        activeSuggestion = null
    }

    fun evaluate(
        enabled: Boolean,
        currentMode: CameraMode,
        hal: HalSceneSignals,
        nowMs: Long = System.currentTimeMillis(),
    ): AiSceneSuggestion? {
        if (!enabled || currentMode.isVideo) {
            activeSuggestion = null
            candidateType = null
            return null
        }

        val m = latestMetrics
        val raw = classify(currentMode, hal, m)
        if (raw == null) {
            candidateType = null
            activeSuggestion = null
            return null
        }

        val dismissExp = dismissedUntilMs[raw.type] ?: 0L
        val appliedExp = appliedUntilMs[raw.type] ?: 0L
        if (nowMs < dismissExp || nowMs < appliedExp) {
            if (activeSuggestion?.type == raw.type) activeSuggestion = null
            return null
        }

        if (candidateType != raw.type) {
            candidateType = raw.type
            candidateSinceMs = nowMs
            return activeSuggestion
        }

        // Temporal hysteresis: require >= 1.15s steady detection before popping suggestion pill
        if (nowMs - candidateSinceMs >= 1150L) {
            activeSuggestion = raw
        }
        return activeSuggestion
    }

    private fun classify(
        currentMode: CameraMode,
        hal: HalSceneSignals,
        m: SceneFrameMetrics,
    ): AiSceneSuggestion? {
        val isLowLight = hal.iso >= 1600 && hal.exposureNs >= 40_000_000L

        // Xiaomi ASD standard scene IDs (when HAL populates xiaomi.ai.asd.sceneDetected / sceneApplied)
        val xiaomiScene = if (hal.asdSceneCode > 0) hal.asdSceneCode else hal.asdSceneApplied

        // 1. Moon (HAL tag or dark sky > 70% + bright compact lunar disc)
        val halMoon = hal.asdMoonDetected || xiaomiScene == 35
        if (halMoon ||
            (m.darkRatio >= 0.72f && m.centerBrightSpotRatio in 0.03f..0.38f && m.avgLuma < 0.22f && hal.focusDiopters < 1.2f)
        ) {
            val src = if (halMoon) "ASD-HAL" else "On-Device"
            return AiSceneSuggestion(
                type = SceneSuggestionType.MOON,
                confidence = if (halMoon) 0.96f else 0.82f,
                source = src,
                detailAr = "خفض EV -2.5 وتكبير 4x لإبراز فوهات القمر",
            )
        }

        // 2. Fireworks (HAL tag or dark sky + vivid colorful bursts)
        if (hal.asdFireworksDetected ||
            (m.darkRatio >= 0.62f && m.vividNightSparksRatio >= 0.045f && isLowLight)
        ) {
            val src = if (hal.asdFireworksDetected) "ASD-HAL" else "On-Device"
            return AiSceneSuggestion(
                type = SceneSuggestionType.FIREWORKS,
                confidence = if (hal.asdFireworksDetected) 0.94f else 0.78f,
                source = src,
                detailAr = "تعريض 1s وتثبيت إبراز ألوان الألعاب النارية",
            )
        }

        // 3. Backlit Face / Person (HAL backlit / faces detected + high clipped background)
        val halBacklit = xiaomiScene == 23 || hal.mtkAsdSceneCode == 7
        if ((hal.faceCount > 0 || halBacklit) && (halBacklit || m.clippedRatio >= 0.08f || m.brightRatio >= 0.34f) && m.avgLuma < 0.62f) {
            return AiSceneSuggestion(
                type = SceneSuggestionType.BACKLIT,
                confidence = if (halBacklit) 0.95f else 0.90f,
                source = if (halBacklit) "ASD-HAL" else "Face+AE",
                detailAr = "تفعيل HDR+ محسن وحماية البشرة ضد الإضاءة الخلفية",
            )
        }

        // 4. Person / Face -> Native Portrait Mode suggestion (skip if already in Portrait or Long Exposure)
        val halPortrait = hal.faceCount > 0 || xiaomiScene == 25 || hal.mtkAsdSceneCode == 2
        if (halPortrait && currentMode != CameraMode.PORTRAIT && currentMode != CameraMode.LONG_EXPOSURE) {
            return AiSceneSuggestion(
                type = SceneSuggestionType.PERSON_PORTRAIT,
                confidence = 0.92f,
                source = if (xiaomiScene == 25 || hal.mtkAsdSceneCode == 2) "ASD-HAL" else "Face-HAL",
                detailAr = "تفعيل وضع البورتريه الأصلي بعزل العدسة وحماية البشرة",
            )
        }

        // 5. Document / Text (HAL tag or white paper + crisp high-contrast edges at close range)
        val halDoc = hal.asdDocumentDetected || xiaomiScene == 21
        if (halDoc ||
            (m.whitePaperRatio >= 0.48f && m.highContrastTextRatio >= 0.045f && hal.focusDiopters >= 1.4f)
        ) {
            val src = if (halDoc) "ASD-HAL" else "On-Device"
            return AiSceneSuggestion(
                type = SceneSuggestionType.DOCUMENT,
                confidence = if (halDoc) 0.95f else 0.80f,
                source = src,
                detailAr = "إيقاف HDR وتوازن أبيض نقي لوضوح النصوص",
            )
        }

        // 6. Native UltraWide Recommendation (xiaomi.ai.misd.ultraWideRecommended)
        if (hal.misdUltraWideRecommended && currentMode == CameraMode.PHOTO && hal.zoomRatio <= 1.05f) {
            return AiSceneSuggestion(
                type = SceneSuggestionType.ULTRAWIDE,
                confidence = 0.93f,
                source = "MISD-HAL",
                detailAr = "المشهد واسع — التبديل للعدسة الواسعة 0.6x مع تصحيح LDC",
            )
        }

        // 7. Night / Low-Light (native superNightCaptureMode or AE low-light)
        val halNight = hal.misdSuperNightMode > 0 || xiaomiScene == 10 || hal.mtkAsdSceneCode == 1
        if ((halNight || isLowLight) && currentMode == CameraMode.PHOTO) {
            return AiSceneSuggestion(
                type = SceneSuggestionType.NIGHT,
                confidence = if (halNight) 0.94f else 0.88f,
                source = if (halNight) "MISD-HAL" else "AE-HAL",
                detailAr = "تفعيل الوضع الليلي لتكديس إطارات أعمق ونويز أقل",
            )
        }

        // 8. Food (HAL food scene or close focus + warm appetizing red/orange/amber tones)
        val halFood = xiaomiScene == 3
        if (halFood || (hal.focusDiopters >= 1.6f && m.warmFoodRatio >= 0.30f && m.avgLuma in 0.25f..0.82f)) {
            return AiSceneSuggestion(
                type = SceneSuggestionType.FOOD,
                confidence = if (halFood) 0.93f else 0.80f,
                source = if (halFood) "ASD-HAL" else "On-Device",
                detailAr = "دفء وتباين شهي يبرز تفاصيل وألوان الطعام",
            )
        }

        // 9. Water / Stream (cool cyan/blue lower frame + landscape focus -> silky long exposure option)
        val halWater = xiaomiScene == 18 || xiaomiScene == 34
        if (currentMode != CameraMode.LONG_EXPOSURE &&
            (halWater || (m.waterCyanBottomRatio >= 0.34f && hal.focusDiopters < 1.2f && !isLowLight))
        ) {
            return AiSceneSuggestion(
                type = SceneSuggestionType.WATER,
                confidence = if (halWater) 0.90f else 0.76f,
                source = if (halWater) "ASD-HAL" else "On-Device",
                detailAr = "وضع التعريض الطويل 2s لتنعيم حركة المياه",
            )
        }

        // 10. Landscape (HAL sky/landscape or Blue sky in top + Foliage or Water below)
        val halLandscape = xiaomiScene == 11 || xiaomiScene == 16 || hal.mtkAsdSceneCode == 3
        if (halLandscape || (m.skyBlueTopRatio >= 0.28f && (m.greenFoliageRatio >= 0.16f || m.waterCyanBottomRatio >= 0.18f))) {
            return AiSceneSuggestion(
                type = SceneSuggestionType.LANDSCAPE,
                confidence = if (halLandscape) 0.92f else 0.84f,
                source = if (halLandscape) "ASD-HAL" else "On-Device",
                detailAr = "تفعيل HDR+ محسن لحماية السماء وتوازن الطبيعة",
            )
        }

        // 11. Trees / Foliage (HAL green plants or rich natural greens)
        val halFoliage = xiaomiScene == 1 || xiaomiScene == 9
        if (halFoliage || (m.greenFoliageRatio >= 0.32f && !isLowLight)) {
            return AiSceneSuggestion(
                type = SceneSuggestionType.FOLIAGE,
                confidence = if (halFoliage) 0.91f else 0.78f,
                source = if (halFoliage) "ASD-HAL" else "On-Device",
                detailAr = "ضبط ألوان الأشجار بأخضر طبيعي بدون تشبع مبالغ",
            )
        }

        return null
    }
}
