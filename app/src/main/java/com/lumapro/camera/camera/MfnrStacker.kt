package com.lumapro.camera.camera

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Real Multi-Frame Noise Reduction (MFNR) burst stacker.
 * Averages 4 rapid frames with per-pixel motion-ghost rejection so stationary shadows & faces
 * get ~2x lower random sensor noise (SNR boost) without ghosting moving objects!
 */
object MfnrStacker {

    fun stackFrames(frames: List<Bitmap>): Bitmap {
        if (frames.isEmpty()) throw IllegalArgumentException("No frames to stack")
        if (frames.size == 1) return frames[0].copy(Bitmap.Config.ARGB_8888, false)

        val base = frames[0]
        val w = base.width
        val h = base.height
        val total = w * h

        val basePixels = IntArray(total)
        base.getPixels(basePixels, 0, w, 0, 0, w, h)

        val sumR = IntArray(total)
        val sumG = IntArray(total)
        val sumB = IntArray(total)
        val weight = IntArray(total)

        // Seed with base frame (weight 2 for sharpness anchor)
        for (i in 0 until total) {
            val p = basePixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            sumR[i] = r * 2
            sumG[i] = g * 2
            sumB[i] = b * 2
            weight[i] = 2
        }

        val framePixels = IntArray(total)
        val motionThreshold = 34 // Reject pixels that moved >34/255 to prevent motion ghosting

        for (f in 1 until frames.size) {
            val bmp = frames[f]
            if (bmp.width != w || bmp.height != h) continue
            bmp.getPixels(framePixels, 0, w, 0, 0, w, h)
            for (i in 0 until total) {
                val bp = basePixels[i]
                val br = (bp shr 16) and 0xFF
                val bg = (bp shr 8) and 0xFF
                val bb = bp and 0xFF

                val fp = framePixels[i]
                val fr = (fp shr 16) and 0xFF
                val fg = (fp shr 8) and 0xFF
                val fb = fp and 0xFF

                if (abs(fr - br) <= motionThreshold &&
                    abs(fg - bg) <= motionThreshold &&
                    abs(fb - bb) <= motionThreshold
                ) {
                    sumR[i] += fr
                    sumG[i] += fg
                    sumB[i] += fb
                    weight[i] += 1
                }
            }
        }

        val outPixels = IntArray(total)
        for (i in 0 until total) {
            val wt = weight[i]
            val r = (sumR[i] / wt).coerceIn(0, 255)
            val g = (sumG[i] / wt).coerceIn(0, 255)
            val b = (sumB[i] / wt).coerceIn(0, 255)
            outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        return Bitmap.createBitmap(outPixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
