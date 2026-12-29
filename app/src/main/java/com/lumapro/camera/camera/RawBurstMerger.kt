package com.lumapro.camera.camera

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * Shared RAW16 Lens Shading Correction (LSC) container and lightweight live RAW video
 * Green-channel exposure estimator (`VideoPipelineMode.RAW_DIRECT_LOG`).
 *
 * Phase 4 cleanup: legacy Java `StreamingSession`, `SabreBurstSession`, `MergedRawResult`,
 * and `SabreBurstResult` still-capture allocators have been deleted; all computational RAW
 * still bursts now run natively in `raw_ring_buffer.cpp` + `neon_align.cpp` + Vulkan 1.3 Compute.
 */
object RawBurstMerger {

    /**
     * Hardware per-unit factory Lens Shading Correction (LSC) map from Camera2
     * (`STATISTICS_LENS_SHADING_CORRECTION_MAP`): eliminates optical f/1.5 bright-center vignette
     * and radial color shading across RAW_SENSOR frames.
     */
    data class LensShadingData(
        val cols: Int,
        val rows: Int,
        val rgbaGains: FloatArray, // cols * rows * 4 floats: [R, G_avg, B, 1.0]
    ) {
        fun sampleGreen(uNorm: Float, vNorm: Float): Float {
            if (cols <= 1 && rows <= 1) return rgbaGains.getOrElse(1) { 1f }
            val fx = uNorm.coerceIn(0f, 1f) * (cols - 1).coerceAtLeast(0)
            val fy = vNorm.coerceIn(0f, 1f) * (rows - 1).coerceAtLeast(0)
            val x0 = fx.toInt().coerceIn(0, cols - 1)
            val y0 = fy.toInt().coerceIn(0, rows - 1)
            val x1 = (x0 + 1).coerceAtMost(cols - 1)
            val y1 = (y0 + 1).coerceAtMost(rows - 1)
            val tx = fx - x0
            val ty = fy - y0
            val g00 = rgbaGains[(y0 * cols + x0) * 4 + 1]
            val g10 = rgbaGains[(y0 * cols + x1) * 4 + 1]
            val g01 = rgbaGains[(y1 * cols + x0) * 4 + 1]
            val g11 = rgbaGains[(y1 * cols + x1) * 4 + 1]
            val top = g00 + (g10 - g00) * tx
            val bot = g01 + (g11 - g01) * tx
            return top + (bot - top) * ty
        }

        companion object {
            val IDENTITY = LensShadingData(1, 1, floatArrayOf(1f, 1f, 1f, 1f))
        }
    }

    /**
     * Lightweight sub-sampled Green-channel auto-exposure estimator used by live RAW DirectLog video.
     */
    fun estimateLiveRawAutoGain(
        rawBytes: ByteBuffer,
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        blackLevel: Float,
        whiteLevel: Float,
        cfaPattern: Int = 0,
        lensShading: LensShadingData = LensShadingData.IDENTITY,
    ): Float {
        val range = (whiteLevel - blackLevel).coerceAtLeast(255f)
        val greenParity = if (cfaPattern == 0 || cfaPattern == 3) 1 else 0
        val samples = ArrayList<Float>(400)
        val yStep = max(2, height / 16) and -2
        val xStep = max(2, width / 24) and -2
        val dup = rawBytes.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val cap = dup.limit()
        var y = yStep
        while (y < height - yStep) {
            val rowOff = y * rowStrideBytes
            val gx = if ((y and 1) == greenParity) 0 else 1
            val vNorm = y.toFloat() / max(1, height - 1).toFloat()
            var x = xStep + gx
            while (x < width - xStep) {
                val pos = rowOff + x * 2
                if (pos + 1 < cap) {
                    val lo = dup.get(pos).toInt() and 0xFF
                    val hi = dup.get(pos + 1).toInt() and 0xFF
                    val v = lo or (hi shl 8)
                    val uNorm = x.toFloat() / max(1, width - 1).toFloat()
                    val lin = (((v - blackLevel) / range).coerceIn(0f, 1f) * lensShading.sampleGreen(uNorm, vNorm)).coerceIn(0f, 2f)
                    samples.add(lin)
                }
                x += xStep
            }
            y += yStep
        }
        return computeGreenAutoExposureGain(samples).first.coerceIn(0.65f, 4.5f)
    }

    private fun computeGreenAutoExposureGain(samples: ArrayList<Float>): Triple<Float, Float, Float> {
        if (samples.size < 32) return Triple(1.45f, 2.8f, 0.0028f)
        samples.sort()
        val p015 = samples[(samples.size * 0.015).toInt()].coerceAtLeast(0f)
        val p50 = samples[(samples.size * 0.50).toInt()].coerceAtLeast(0.015f)
        val p90 = samples[(samples.size * 0.90).toInt()].coerceAtLeast(0.05f)
        val p98 = samples[(samples.size * 0.98).toInt()].coerceAtLeast(0.08f)
        val gainForMid = 0.175f / p50
        val maxGainForSurfaces = (0.72f / p90).coerceIn(0.75f, 4.6f)
        val maxGainForHighlights = (1.60f / p98).coerceIn(0.95f, 4.8f)
        val ceiling = min(maxGainForSurfaces, maxGainForHighlights)
        val chosen = min(gainForMid, ceiling).coerceIn(0.65f, 4.6f)
        val blackFloor = (p015 * chosen * 0.38f).coerceIn(0.0020f, 0.0075f)
        return Triple(chosen, ceiling, blackFloor)
    }
}
