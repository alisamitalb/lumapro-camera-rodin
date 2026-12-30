package com.lumapro.camera.camera

import java.nio.ByteBuffer

/**
 * Phase 5B Unified NDK `AHardwareBuffer` + Vulkan 1.3 Compute still pipeline (`liblumapro_native.so`).
 *
 * Handles ALL computational RAW still modes zero-copy with 0 MB full-res Java Bitmap heap allocation:
 * - Photo 50MP / 12MP Sabre HDR+ (exact verified v14.0.1 Natural baseline preserved!)
 * - Smart Night Mode RAW (Handheld + Gyro Tripod up to 30F)
 * - Computational Long Exposure (equal-weight temporal accumulation JPEG + Merged DNG)
 * - Pure Zero (minimal single-frame, zero synthetic sharpening/denoise)
 * - Merged 16-bit Multi-Frame Linear DNG + Single-Frame DNG
 * - Dual 3D `.cube` LUTs (Baked 33^3 Leica/Zeiss/Sony/iPhone/Portra/Fuji + User Custom LUT)
 * - Native ISO 21496-1 / hdrgm XMP / MPF Ultra HDR Gain Map streaming directly to MediaStore fd!
 */
class VulkanComputeStillPipeline {
    val backendName: String = "Vulkan1.3-Compute-AHB"

    val isAvailable: Boolean
        get() = NativeRawPipeline.isNativeLoaded && NativeRawPipeline.isVulkanComputeReady()

    @Volatile
    var lastError: String? = null
        private set

    fun activePipelineLabel(): String = if (isAvailable) {
        "NDK AHB RAW16 + ZSL Ring -> Vulkan 1.3 Q1/2 (Dual 3DLUT + UltraHDR + MergedDNG)"
    } else {
        "Vulkan 1.3 Compute unavailable (${NativeRawPipeline.loadError ?: "init failed"})"
    }

    fun developDetachedBurstToJpegFd(
        ringHandle: Long,
        burstId: Long,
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
        applyPresetLut: Boolean,
        gradeFloats: FloatArray,
        outDngDirectBuf: ByteBuffer?,
        mergedMultiFrameDng: Boolean,
        ultraHdrEnabled: Boolean,
        aperture: Float,
        focalLengthMm: Float,
        exifSoftware: String,
        exifDateTime: String,
        outFd: Int,
    ): NativeRawPipeline.NativeVulkanResult? {
        val res = NativeRawPipeline.developDetachedBurstVulkanToFd(
            handle = ringHandle,
            burstId = burstId,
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
            applyPresetLut = applyPresetLut,
            gradeFloats = gradeFloats,
            outDngDirectBuf = outDngDirectBuf,
            mergedMultiFrameDng = mergedMultiFrameDng,
            ultraHdrEnabled = ultraHdrEnabled,
            aperture = aperture,
            focalLengthMm = focalLengthMm,
            exifSoftware = exifSoftware,
            exifDateTime = exifDateTime,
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
