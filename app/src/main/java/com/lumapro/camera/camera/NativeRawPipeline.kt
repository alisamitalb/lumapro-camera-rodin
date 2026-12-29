package com.lumapro.camera.camera

import android.view.Surface
import androidx.annotation.Keep
import com.lumapro.camera.model.CustomLutInfo
import java.nio.ByteBuffer

/**
 * Phase 4 JNI Bridge to `liblumapro_native.so` (C++20, arm64-v8a):
 * - Zero-copy `AImageReader_newWithUsage(..., AIMAGE_FORMAT_RAW16, ...)` backed by DMA-BUF `AHardwareBuffer`s
 * - Online ARMv9 NEON Green Laplacian sharpness eviction (keeps sharpest frames without BufferQueue stall)
 * - 4-thread ARMv9 NEON 4-Level Gaussian Pyramid + Inverse-Compositional Lucas-Kanade (<0.01 px) alignment
 * - Unified Vulkan 1.3 Compute still engine for Photo 50MP/12MP, Night Mode RAW, RAW+DNG, and 3D `.cube` LUTs
 * - Zero-heap streaming Q98 4:4:4 JPEG encoder writing directly to the MediaStore file descriptor
 */
object NativeRawPipeline {

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("lumapro_native")
            isNativeLoaded = true
            loadError = null
        } catch (t: Throwable) {
            isNativeLoaded = false
            loadError = t.message ?: t.javaClass.simpleName
        }
    }

    @Keep
    fun interface FrameListener {
        fun onNativeFrameReceived(receivedCount: Int, keptCount: Int, targetCount: Int)
    }

    @Keep
    class NativeVulkanResult(
        val ok: Boolean,
        val outWidth: Int,
        val outHeight: Int,
        val refIso: Int,
        val refExposureNs: Long,
        val refTimestampNs: Long,
        val hadHighlightBracket: Boolean,
        val dngRaw16Written: Boolean,
        val usedCustomLut: Boolean,
        val keptFrames: Int,
        val zeroCopyAhbFrames: Int,
        val alignDurationMs: Double,
        val vkDurationMs: Double,
        val jpegDurationMs: Double,
        val jpegBytes: Long,
        val thumbRgba160: ByteArray?,
        val errorMsg: String,
    )

    @Volatile
    private var cachedVkSummary: String? = null

    @Volatile
    private var cachedVkReport: String? = null

    fun probeVulkanSummary(): String {
        if (!isNativeLoaded) return "Native NDK not loaded (${loadError ?: "unknown"})"
        cachedVkSummary?.let { return it }
        return try {
            nativeProbeVulkanSummary().also { cachedVkSummary = it }
        } catch (t: Throwable) {
            "Native VK probe err: ${t.message}"
        }
    }

    fun probeVulkanFullReport(): String {
        if (!isNativeLoaded) return "Native Vulkan 1.3 Probe : UNAVAILABLE (${loadError ?: "library not loaded"})\n"
        cachedVkReport?.let { return it }
        return try {
            nativeProbeVulkanFullReport().also { cachedVkReport = it }
        } catch (t: Throwable) {
            "Native Vulkan 1.3 Probe : ERROR (${t.message})\n"
        }
    }

    fun isVulkanComputeReady(): Boolean {
        if (!isNativeLoaded) return false
        return try {
            nativeIsVulkanComputeReady()
        } catch (_: Throwable) {
            false
        }
    }

    fun getVulkanEngineSummary(): String {
        if (!isNativeLoaded) return "VulkanCompute: OFF (${loadError ?: "NDK not loaded"})"
        return try {
            nativeGetVulkanEngineSummary()
        } catch (t: Throwable) {
            "VulkanCompute: ERROR (${t.message})"
        }
    }

    fun setVulkanCustomLut3D(lut: CustomLutInfo?) {
        if (!isNativeLoaded) return
        try {
            if (lut == null) {
                nativeSetVulkanCustomLut3D(0, null)
            } else {
                nativeSetVulkanCustomLut3D(lut.size, lut.rgbBytes)
            }
        } catch (_: Throwable) {}
    }

    fun createRing(
        width: Int,
        height: Int,
        desiredMaxImages: Int = 24,
        listener: FrameListener? = null,
    ): Long {
        if (!isNativeLoaded) return 0L
        return try {
            nativeCreateRawRing(width, height, desiredMaxImages, listener)
        } catch (_: Throwable) {
            0L
        }
    }

    fun getRingSurface(handle: Long): Surface? {
        if (!isNativeLoaded || handle == 0L) return null
        return try {
            nativeGetRingSurface(handle)
        } catch (_: Throwable) {
            null
        }
    }

    fun getRingInfoSummary(handle: Long): String {
        if (!isNativeLoaded || handle == 0L) return "Native ring inactive"
        return try {
            nativeGetRingInfoSummary(handle)
        } catch (_: Throwable) {
            "Native ring inactive"
        }
    }

    fun startBurst(
        handle: Long,
        targetCount: Int,
        usesShasta: Boolean,
        isNightMode: Boolean,
        cfaPattern: Int,
        blackLevel: Float,
        whiteLevel: Float,
        hdrPlusEnhanced: Boolean,
        fallbackIso: Int,
        fallbackExpNs: Long,
    ): Boolean {
        if (!isNativeLoaded || handle == 0L) return false
        return try {
            nativeStartBurst(
                handle,
                targetCount,
                usesShasta,
                isNightMode,
                cfaPattern,
                blackLevel,
                whiteLevel,
                hdrPlusEnhanced,
                fallbackIso,
                fallbackExpNs,
            )
        } catch (_: Throwable) {
            false
        }
    }

    fun cancelBurst(handle: Long) {
        if (!isNativeLoaded || handle == 0L) return
        try {
            nativeCancelBurst(handle)
        } catch (_: Throwable) {}
    }

    fun attachCaptureResult(
        handle: Long,
        timestampNs: Long,
        iso: Int,
        exposureNs: Long,
        forceShastaDark: Boolean,
    ) {
        if (!isNativeLoaded || handle == 0L) return
        try {
            nativeAttachCaptureResult(handle, timestampNs, iso, exposureNs, forceShastaDark)
        } catch (_: Throwable) {}
    }

    fun getBurstReceivedCount(handle: Long): Int {
        if (!isNativeLoaded || handle == 0L) return 0
        return try {
            nativeGetBurstReceivedCount(handle)
        } catch (_: Throwable) {
            0
        }
    }

    fun finalizeAndDevelopVulkanToFd(
        handle: Long,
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
    ): NativeVulkanResult? {
        if (!isNativeLoaded || handle == 0L || outFd < 0) return null
        return try {
            nativeFinalizeAndDevelopVulkanToFd(
                handle,
                blackLevel4,
                awbGains,
                ccmColMajor,
                lsc.cols,
                lsc.rows,
                lsc.rgbaGains,
                photoRawGain,
                sensorRotation,
                mirrorX,
                zoomRatio,
                upscaleFactor,
                presetId,
                if (skinGuard) 1 else 0,
                applyCustomLut,
                lutIntensity,
                gradeFloats,
                outDngDirectBuf,
                outFd,
            )
        } catch (t: Throwable) {
            NativeVulkanResult(
                ok = false,
                outWidth = 0,
                outHeight = 0,
                refIso = 100,
                refExposureNs = 0L,
                refTimestampNs = 0L,
                hadHighlightBracket = false,
                dngRaw16Written = false,
                usedCustomLut = false,
                keptFrames = 0,
                zeroCopyAhbFrames = 0,
                alignDurationMs = 0.0,
                vkDurationMs = 0.0,
                jpegDurationMs = 0.0,
                jpegBytes = 0L,
                thumbRgba160 = null,
                errorMsg = t.message ?: t.javaClass.simpleName,
            )
        }
    }

    fun destroyRing(handle: Long) {
        if (!isNativeLoaded || handle == 0L) return
        try {
            nativeDestroyRawRing(handle)
        } catch (_: Throwable) {}
    }

    @JvmStatic
    private external fun nativeProbeVulkanSummary(): String

    @JvmStatic
    private external fun nativeProbeVulkanFullReport(): String

    @JvmStatic
    private external fun nativeIsVulkanComputeReady(): Boolean

    @JvmStatic
    private external fun nativeGetVulkanEngineSummary(): String

    @JvmStatic
    private external fun nativeSetVulkanCustomLut3D(size: Int, rgbBytes: ByteArray?)

    @JvmStatic
    private external fun nativeCreateRawRing(
        width: Int,
        height: Int,
        desiredMaxImages: Int,
        frameListener: FrameListener?,
    ): Long

    @JvmStatic
    private external fun nativeGetRingSurface(handle: Long): Surface?

    @JvmStatic
    private external fun nativeGetRingInfoSummary(handle: Long): String

    @JvmStatic
    private external fun nativeStartBurst(
        handle: Long,
        targetCount: Int,
        usesShasta: Boolean,
        isNightMode: Boolean,
        cfaPattern: Int,
        blackLevel: Float,
        whiteLevel: Float,
        hdrPlusEnhanced: Boolean,
        fallbackIso: Int,
        fallbackExpNs: Long,
    ): Boolean

    @JvmStatic
    private external fun nativeCancelBurst(handle: Long)

    @JvmStatic
    private external fun nativeAttachCaptureResult(
        handle: Long,
        timestampNs: Long,
        iso: Int,
        exposureNs: Long,
        forceShastaDark: Boolean,
    )

    @JvmStatic
    private external fun nativeGetBurstReceivedCount(handle: Long): Int

    @JvmStatic
    private external fun nativeFinalizeAndDevelopVulkanToFd(
        handle: Long,
        blackLevel4: FloatArray,
        awbGains: FloatArray,
        ccmColMajor: FloatArray,
        lscCols: Int,
        lscRows: Int,
        lscRgba: FloatArray,
        photoRawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        presetId: Int,
        skinGuard: Int,
        applyCustomLut: Boolean,
        lutIntensity: Float,
        gradeFloats: FloatArray,
        outDngDirectBuf: ByteBuffer?,
        outFd: Int,
    ): NativeVulkanResult?

    @JvmStatic
    private external fun nativeDestroyRawRing(handle: Long)
}
