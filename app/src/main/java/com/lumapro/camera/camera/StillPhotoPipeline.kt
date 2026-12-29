package com.lumapro.camera.camera

import java.nio.ByteBuffer

/**
 * Phase 4 Unified NDK `AHardwareBuffer` + Vulkan 1.3 Compute still pipeline (`liblumapro_native.so`).
 *
 * Legacy OpenGL ES still-capture (`LegacyGlStillPipeline`, `StillPipelineRouter`, `StillPipelineFlags`,
 * and `USE_LEGACY_GL_STILLS`) has been completely removed after Phase 3 verification on POCO X7 Pro (`rodin`).
 *
 * Handles ALL computational RAW still modes zero-copy with 0 MB full-res Java Bitmap heap allocation:
 * - Photo 50MP Sabre HDR+ (2.0x super-res)
 * - Photo 12MP Sabre HDR+ (1.0x native)
 * - Night Mode RAW (deep multi-frame Green-only Wiener + Night LTM shadow lift)
 * - RAW+DNG (simultaneous zero-heap DirectByteBuffer DNG from sharpest Reference frame + Vulkan Q98 JPEG)
 * - Custom `.cube` 3D LUTs (17/33/65-cube hardware-filtered `VK_IMAGE_TYPE_3D` in `03_hdr_resolve_grade.comp`)
 */
class VulkanComputeStillPipeline {
    val backendName: String = "Vulkan1.3-Compute-AHB"

    val isAvailable: Boolean
        get() = NativeRawPipeline.isNativeLoaded && NativeRawPipeline.isVulkanComputeReady()

    @Volatile
    var lastError: String? = null
        private set

    fun activePipelineLabel(): String = if (isAvailable) {
        "NDK AHB RAW16 + NEON IC-LK -> Vulkan 1.3 Compute (3D LUT + Night + DNG) -> Streaming JPEG"
    } else {
        "Vulkan 1.3 Compute unavailable (${NativeRawPipeline.loadError ?: "init failed"})"
    }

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
        applyCustomLut: Boolean,
        lutIntensity: Float,
        gradeFloats: FloatArray,
        outDngDirectBuf: ByteBuffer?,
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
            applyCustomLut = applyCustomLut,
            lutIntensity = lutIntensity,
            gradeFloats = gradeFloats,
            outDngDirectBuf = outDngDirectBuf,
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
}
