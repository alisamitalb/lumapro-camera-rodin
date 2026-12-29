package com.lumapro.camera.camera

import android.graphics.Bitmap
import com.lumapro.camera.BuildConfig
import com.lumapro.camera.gl.CinemaGlEngine

/**
 * Compile-time + runtime cutover guard for deprecating OpenGL ES fragment-shader still capture
 * (`CinemaGlEngine.developSabreBurstOnGpu` / `developMergedRawOnGpu`) in favor of the
 * Phase 2/3 NDK `AHardwareBuffer` + Vulkan Compute still pipeline.
 *
 * Lifecycle:
 * - Phase 1 (HAL probe & bring-up seam): `BuildConfig.USE_LEGACY_GL_STILLS = true` (safe fallback).
 * - Phase 2/3 (NDK ZSL ring + Vulkan Compute bring-up): runtime toggleable for A/B verification on `rodin`.
 * - Post-verification cutover: flip `BuildConfig.USE_LEGACY_GL_STILLS = false` in `app/build.gradle.kts`.
 * - Phase 4 cleanup: delete `LegacyGlStillPipeline` and all still-capture methods/shaders from `CinemaGlEngine`.
 */
object StillPipelineFlags {
    const val COMPILE_TIME_USE_LEGACY_GL_STILLS: Boolean = BuildConfig.USE_LEGACY_GL_STILLS
    const val COMPILE_TIME_USE_NATIVE_RAW_RING: Boolean = BuildConfig.USE_NATIVE_RAW_RING

    @Volatile
    var useLegacyGlStills: Boolean = BuildConfig.USE_LEGACY_GL_STILLS

    @Volatile
    var useNativeRawRing: Boolean = BuildConfig.USE_NATIVE_RAW_RING

    fun activeStillBackendLabel(): String {
        val ringTag = if (useNativeRawRing && NativeRawPipeline.isNativeLoaded) {
            "NDK AHB RAW16 + NEON IC-LK"
        } else {
            "Legacy Java ImageReader + Kotlin Align"
        }
        val vkReady = NativeRawPipeline.isVulkanComputeReady()
        val devTag = when {
            !useLegacyGlStills && useNativeRawRing && vkReady ->
                "Vulkan 1.3 Compute AHB -> Streaming JPEG (USE_LEGACY_GL_STILLS=false)"
            !useLegacyGlStills && !vkReady ->
                "Legacy GLES3 Fallback (Vulkan Compute unavailable)"
            else ->
                "Legacy GLES3 Develop (USE_LEGACY_GL_STILLS=true)"
        }
        return "$ringTag -> $devTag"
    }
}

/**
 * Hardware-agnostic still-photo development seam.
 * Decouples `LumaCameraController` from `CinemaGlEngine` still-capture internals so the
 * OpenGL ES fragment path can be swapped out and deleted cleanly after Vulkan Compute verification.
 */
interface StillPhotoPipeline {
    val backendName: String
    val isAvailable: Boolean
    val lastError: String?

    fun developSabreBurst(
        burst: RawBurstMerger.SabreBurstResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        onResult: (Bitmap?) -> Unit,
    )

    fun developMergedRaw(
        merged: RawBurstMerger.MergedRawResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        onResult: (Bitmap?) -> Unit,
    )
}

/**
 * Temporary adapter wrapping the legacy OpenGL ES 3.0 fragment-shader still-capture passes
 * in `CinemaGlEngine`. Scheduled for complete removal in Phase 4 once `VulkanComputeStillPipeline`
 * passes on-device parity & regression gates on POCO X7 Pro (`rodin`).
 */
class LegacyGlStillPipeline(
    private val glEngine: CinemaGlEngine,
) : StillPhotoPipeline {
    override val backendName: String = "LegacyGLES3"
    override val isAvailable: Boolean = true
    override val lastError: String?
        get() = glEngine.lastRawError

    override fun developSabreBurst(
        burst: RawBurstMerger.SabreBurstResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        onResult: (Bitmap?) -> Unit,
    ) {
        glEngine.developSabreBurstOnGpu(
            burst = burst,
            rawGain = rawGain,
            sensorRotation = sensorRotation,
            mirrorX = mirrorX,
            zoomRatio = zoomRatio,
            upscaleFactor = upscaleFactor,
            onResult = onResult,
        )
    }

    override fun developMergedRaw(
        merged: RawBurstMerger.MergedRawResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        onResult: (Bitmap?) -> Unit,
    ) {
        glEngine.developMergedRawOnGpu(
            merged = merged,
            rawGain = rawGain,
            sensorRotation = sensorRotation,
            mirrorX = mirrorX,
            zoomRatio = zoomRatio,
            upscaleFactor = upscaleFactor,
            onResult = onResult,
        )
    }
}

/**
 * Phase 3 NDK `AHardwareBuffer` + Vulkan 1.3 Compute still pipeline (`liblumapro_native.so`).
 * Imports `RAW16` `AHardwareBuffer`s zero-copy as `VK_FORMAT_R16_UINT`, runs 4 offline-compiled
 * SPIR-V compute shaders on Mali-G720 MC7, and streams 4:4:4 Q98 JPEG directly to the MediaStore fd
 * with 0 MB full-res Java Bitmap heap allocation.
 */
class VulkanComputeStillPipeline : StillPhotoPipeline {
    override val backendName: String = "Vulkan1.3-Compute-AHB"
    override val isAvailable: Boolean
        get() = NativeRawPipeline.isNativeLoaded && NativeRawPipeline.isVulkanComputeReady()

    @Volatile
    override var lastError: String? = null
        private set

    fun developNativeRingToJpegFd(
        ringHandle: Long,
        blackLevel4: FloatArray,
        awbGains: FloatArray,
        ccmColMajor: FloatArray,
        lsc: RawBurstMerger.LensShadingData,
        photoRawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        presetId: Int,
        skinGuard: Boolean,
        gradeFloats: FloatArray,
        outFd: Int,
    ): NativeRawPipeline.NativeVulkanResult? {
        val res = NativeRawPipeline.finalizeAndDevelopVulkanToFd(
            handle = ringHandle,
            blackLevel4 = blackLevel4,
            awbGains = awbGains,
            ccmColMajor = ccmColMajor,
            lsc = lsc,
            photoRawGain = photoRawGain,
            sensorRotation = sensorRotation,
            mirrorX = mirrorX,
            zoomRatio = zoomRatio,
            upscaleFactor = upscaleFactor,
            presetId = presetId,
            skinGuard = skinGuard,
            gradeFloats = gradeFloats,
            outFd = outFd,
        )
        lastError = if (res == null) {
            "Vulkan Compute JNI returned null"
        } else if (!res.ok) {
            res.errorMsg.ifBlank { "Vulkan Compute failed" }
        } else {
            null
        }
        return res
    }

    override fun developSabreBurst(
        burst: RawBurstMerger.SabreBurstResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        onResult: (Bitmap?) -> Unit,
    ) {
        lastError = "VulkanComputeStillPipeline requires direct NDK ring fd path"
        onResult(null)
    }

    override fun developMergedRaw(
        merged: RawBurstMerger.MergedRawResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        onResult: (Bitmap?) -> Unit,
    ) {
        lastError = "VulkanComputeStillPipeline does not handle legacy Java MergedRawResult"
        onResult(null)
    }
}

/**
 * Safe runtime router honoring `StillPipelineFlags.useLegacyGlStills` with automatic fallback
 * to `legacy` if Vulkan Compute is unavailable or a legacy Java/custom-LUT path is required.
 */
class StillPipelineRouter(
    private val legacy: StillPhotoPipeline,
    val vulkan: VulkanComputeStillPipeline = VulkanComputeStillPipeline(),
) : StillPhotoPipeline {

    fun shouldUseVulkanZeroCopy(usesNativeRing: Boolean, hasActiveCustomLut: Boolean): Boolean {
        return usesNativeRing &&
            !hasActiveCustomLut &&
            !StillPipelineFlags.useLegacyGlStills &&
            vulkan.isAvailable
    }

    override val backendName: String
        get() = if (!StillPipelineFlags.useLegacyGlStills && StillPipelineFlags.useNativeRawRing && vulkan.isAvailable) {
            vulkan.backendName
        } else {
            legacy.backendName
        }

    override val isAvailable: Boolean
        get() = legacy.isAvailable || vulkan.isAvailable

    override val lastError: String?
        get() = vulkan.lastError ?: legacy.lastError

    override fun developSabreBurst(
        burst: RawBurstMerger.SabreBurstResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        onResult: (Bitmap?) -> Unit,
    ) {
        // Bitmap-returning Sabre path always routes to legacy GLES3 adapter (Vulkan Compute writes zero-heap directly to fd).
        legacy.developSabreBurst(burst, rawGain, sensorRotation, mirrorX, zoomRatio, upscaleFactor, onResult)
    }

    override fun developMergedRaw(
        merged: RawBurstMerger.MergedRawResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        onResult: (Bitmap?) -> Unit,
    ) {
        legacy.developMergedRaw(merged, rawGain, sensorRotation, mirrorX, zoomRatio, upscaleFactor, onResult)
    }
}
