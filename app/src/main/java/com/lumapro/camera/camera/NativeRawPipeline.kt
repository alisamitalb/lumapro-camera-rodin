package com.lumapro.camera.camera

import android.view.Surface
import androidx.annotation.Keep
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Phase 2 JNI Bridge to `liblumapro_native.so` (C++20, arm64-v8a):
 * - Zero-copy `AImageReader_newWithUsage(..., AIMAGE_FORMAT_RAW16, ...)` backed by DMA-BUF `AHardwareBuffer`s
 * - Online ARMv9 NEON Green Laplacian sharpness eviction (keeps sharpest frames without BufferQueue stall)
 * - 4-thread ARMv9 NEON 4-Level Gaussian Pyramid + Inverse-Compositional Lucas-Kanade (<0.01 px) alignment
 * - Live Vulkan 1.3 `VkPhysicalDevice` + `VK_ANDROID_external_memory_android_hardware_buffer` smoke probe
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
    class NativeAlignedFrame(
        val rawBytes: ByteBuffer,
        val rowStridePixels: Int,
        val flowGrid: FloatArray,
        val gainMatch: Float,
        val isReference: Boolean,
        val isShastaDark: Boolean,
        val ahbFormat: Int,
        val ahbUsageLow32: Int,
        val mappedViaAhbLock: Boolean,
    ) {
        init {
            rawBytes.order(ByteOrder.LITTLE_ENDIAN)
        }
    }

    @Keep
    class NativeAlignedBurst(
        val burstId: Long,
        val width: Int,
        val height: Int,
        val refIso: Int,
        val refExposureNs: Long,
        val hadHighlightBracket: Boolean,
        val autoExposureGain: Float,
        val maxHighlightGain: Float,
        val blackFloor: Float,
        val totalReceived: Int,
        val keptCount: Int,
        val evictedCount: Int,
        val alignDurationMs: Double,
        val mappingMode: String,
        val frames: Array<NativeAlignedFrame>,
    )

    @Keep
    class NativeVulkanResult(
        val ok: Boolean,
        val outWidth: Int,
        val outHeight: Int,
        val refIso: Int,
        val refExposureNs: Long,
        val hadHighlightBracket: Boolean,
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

    fun createRing(
        width: Int,
        height: Int,
        desiredMaxImages: Int = 22,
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

    fun finalizeSabreBurst(
        handle: Long,
        lsc: RawBurstMerger.LensShadingData,
    ): NativeAlignedBurst? {
        if (!isNativeLoaded || handle == 0L) return null
        return try {
            nativeFinalizeSabreBurst(handle, lsc.cols, lsc.rows, lsc.rgbaGains)
        } catch (_: Throwable) {
            null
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
        gradeFloats: FloatArray,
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
                gradeFloats,
                outFd,
            )
        } catch (t: Throwable) {
            NativeVulkanResult(
                ok = false,
                outWidth = 0,
                outHeight = 0,
                refIso = 100,
                refExposureNs = 0L,
                hadHighlightBracket = false,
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

    fun releaseBurst(handle: Long, burstId: Long) {
        if (!isNativeLoaded || burstId == 0L) return
        try {
            nativeReleaseBurst(handle, burstId)
        } catch (_: Throwable) {}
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
    private external fun nativeFinalizeSabreBurst(
        handle: Long,
        lscCols: Int,
        lscRows: Int,
        lscRgba: FloatArray,
    ): NativeAlignedBurst?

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
        gradeFloats: FloatArray,
        outFd: Int,
    ): NativeVulkanResult?

    @JvmStatic
    private external fun nativeReleaseBurst(handle: Long, burstId: Long)

    @JvmStatic
    private external fun nativeDestroyRawRing(handle: Long)
}
