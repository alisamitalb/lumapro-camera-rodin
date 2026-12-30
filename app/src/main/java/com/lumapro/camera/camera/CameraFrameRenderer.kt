package com.lumapro.camera.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.util.Log
import android.media.ExifInterface
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Optional Leica / Hasselblad-inspired clean gallery metadata frame (OFF by default).
 * Appends an understated crisp bottom bar with lens focal length, aperture, shutter, ISO,
 * active preset badge, and customizable camera signature while preserving EXIF tags.
 */
object CameraFrameRenderer {
    private const val TAG = "CameraFrameRenderer"

    data class FrameMeta(
        val focalLength35mm: Int,
        val aperture: Float,
        val shutterText: String,
        val iso: Int,
        val presetName: String,
        val isLeicaStyle: Boolean,
        val isMonochromeStyle: Boolean,
        val signature: String,
    )

    fun applyMetadataFrame(context: Context, jpegUri: Uri, meta: FrameMeta): Boolean {
        var src: Bitmap? = null
        var framed: Bitmap? = null
        try {
            // Snapshot EXIF tags before rewriting JPEG
            val savedExif = mutableMapOf<String, String>()
            context.contentResolver.openInputStream(jpegUri)?.use { exIn ->
                val ex = ExifInterface(exIn)
                val tags = listOf(
                    ExifInterface.TAG_MAKE,
                    ExifInterface.TAG_MODEL,
                    ExifInterface.TAG_SOFTWARE,
                    ExifInterface.TAG_DATETIME_ORIGINAL,
                    ExifInterface.TAG_EXPOSURE_TIME,
                    ExifInterface.TAG_F_NUMBER,
                    ExifInterface.TAG_ISO_SPEED_RATINGS,
                    ExifInterface.TAG_FOCAL_LENGTH,
                    ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                )
                for (t in tags) {
                    ex.getAttribute(t)?.let { savedExif[t] = it }
                }
            }

            src = context.contentResolver.openInputStream(jpegUri)?.use {
                BitmapFactory.decodeStream(it)
            } ?: return false

            val w = src.width
            val h = src.height
            if (w < 320 || h < 320) return false

            val barH = max(120, (minOf(w, h) * 0.115f).roundToInt())
            val outW = w
            val outH = h + barH

            framed = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(framed)
            val bgColor = if (meta.isMonochromeStyle) Color.rgb(18, 18, 20) else Color.rgb(250, 250, 248)
            val primaryText = if (meta.isMonochromeStyle) Color.rgb(242, 242, 245) else Color.rgb(22, 22, 24)
            val secondaryText = if (meta.isMonochromeStyle) Color.rgb(164, 164, 170) else Color.rgb(112, 112, 118)
            val dividerColor = if (meta.isMonochromeStyle) Color.rgb(52, 52, 56) else Color.rgb(224, 224, 220)

            canvas.drawColor(bgColor)
            canvas.drawBitmap(src, 0f, 0f, null)

            // Crisp hairline separator
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = dividerColor
                strokeWidth = max(1.5f, barH * 0.012f)
            }
            canvas.drawLine(0f, h.toFloat(), outW.toFloat(), h.toFloat(), linePaint)

            val padX = barH * 0.42f
            val centerY = h + barH * 0.50f

            // Left: Signature + Leica Crimson Dot or LumaPro Gold Aperture Mark
            val dotR = barH * 0.135f
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (meta.isLeicaStyle) Color.rgb(218, 36, 36) else Color.rgb(232, 186, 48)
                style = Paint.Style.FILL
            }
            val dotCx = padX + dotR
            canvas.drawCircle(dotCx, centerY, dotR, dotPaint)

            val sigPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = primaryText
                textSize = barH * 0.255f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                letterSpacing = 0.03f
            }
            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = secondaryText
                textSize = barH * 0.185f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                letterSpacing = 0.05f
            }

            val textStartX = dotCx + dotR + barH * 0.20f
            val sigLabel = meta.signature.ifBlank { "POCO X7 Pro · LumaPro" }
            canvas.drawText(sigLabel, textStartX, centerY - barH * 0.03f, sigPaint)
            val lookLine = if (meta.presetName.isNotBlank() && meta.presetName != "Natural") {
                "LUMAPRO OPTICS · ${meta.presetName.uppercase()}"
            } else {
                "LUMAPRO COMPUTATIONAL RAW"
            }
            canvas.drawText(lookLine, textStartX, centerY + barH * 0.22f, subPaint)

            // Right: Monospaced / Tabular Optical Exposure Specs
            val specPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = primaryText
                textSize = barH * 0.235f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textAlign = Paint.Align.RIGHT
            }
            val specSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = secondaryText
                textSize = barH * 0.175f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
                textAlign = Paint.Align.RIGHT
            }
            val apStr = "f/%.1f".format(meta.aperture)
            val topSpec = "${meta.focalLength35mm}mm  $apStr  ${meta.shutterText}  ISO ${meta.iso}"
            canvas.drawText(topSpec, outW - padX, centerY - barH * 0.02f, specPaint)
            canvas.drawText("VULKAN 1.3 · 16-BIT LINEAR", outW - padX, centerY + barH * 0.22f, specSubPaint)

            context.contentResolver.openOutputStream(jpegUri, "wt")?.use { out ->
                framed.compress(Bitmap.CompressFormat.JPEG, 96, out)
                out.flush()
            } ?: return false

            if (savedExif.isNotEmpty()) {
                context.contentResolver.openFileDescriptor(jpegUri, "rw")?.use { pfd ->
                    val ex = ExifInterface(pfd.fileDescriptor)
                    for ((k, v) in savedExif) {
                        ex.setAttribute(k, v)
                    }
                    ex.saveAttributes()
                }
            }
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to apply camera frame: ${t.message}")
            return false
        } finally {
            src?.recycle()
            framed?.recycle()
        }
    }
}
