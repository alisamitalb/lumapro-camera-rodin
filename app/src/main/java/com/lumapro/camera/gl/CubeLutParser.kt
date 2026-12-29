package com.lumapro.camera.gl

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.lumapro.camera.model.CustomLutInfo
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale

/**
 * Standard Adobe / DaVinci Resolve 3D .cube LUT parser.
 * Supports 17x17x17, 33x33x33, and 65x65x65 3D LUTs and packs RGB8 data for OpenGL ES 3.0 GL_TEXTURE_3D.
 */
object CubeLutParser {

    fun parseFromUri(context: Context, uri: Uri): CustomLutInfo {
        val displayName = resolveFileName(context, uri)
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("تعذر فتح ملف الـ LUT")

        var lutSize = 0
        var title: String? = null
        val domainMin = floatArrayOf(0f, 0f, 0f)
        val domainMax = floatArrayOf(1f, 1f, 1f)
        val values = ArrayList<Float>(33 * 33 * 33 * 3)

        BufferedReader(InputStreamReader(inputStream)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val trimmed = line!!.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

                val upper = trimmed.uppercase(Locale.US)
                when {
                    upper.startsWith("TITLE") -> {
                        title = trimmed.substringAfter(" ").trim().trim('"')
                    }
                    upper.startsWith("LUT_3D_SIZE") -> {
                        lutSize = trimmed.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
                    }
                    upper.startsWith("LUT_1D_SIZE") -> {
                        throw IllegalArgumentException("هذا ملف 1D LUT — يرجى اختيار ملف 3D .cube LUT")
                    }
                    upper.startsWith("DOMAIN_MIN") -> {
                        val parts = trimmed.split(Regex("\\s+"))
                        if (parts.size >= 4) {
                            domainMin[0] = parts[1].toFloatOrNull() ?: 0f
                            domainMin[1] = parts[2].toFloatOrNull() ?: 0f
                            domainMin[2] = parts[3].toFloatOrNull() ?: 0f
                        }
                    }
                    upper.startsWith("DOMAIN_MAX") -> {
                        val parts = trimmed.split(Regex("\\s+"))
                        if (parts.size >= 4) {
                            domainMax[0] = parts[1].toFloatOrNull() ?: 1f
                            domainMax[1] = parts[2].toFloatOrNull() ?: 1f
                            domainMax[2] = parts[3].toFloatOrNull() ?: 1f
                        }
                    }
                    else -> {
                        val parts = trimmed.split(Regex("\\s+"))
                        if (parts.size >= 3) {
                            val r = parts[0].toFloatOrNull()
                            val g = parts[1].toFloatOrNull()
                            val b = parts[2].toFloatOrNull()
                            if (r != null && g != null && b != null) {
                                values.add(r)
                                values.add(g)
                                values.add(b)
                            }
                        }
                    }
                }
            }
        }

        if (lutSize < 2 || lutSize > 65) {
            throw IllegalArgumentException("حجم الـ LUT غير مدعوم ($lutSize). المدعوم: 17 أو 33 أو 65.")
        }
        val expectedEntries = lutSize * lutSize * lutSize * 3
        if (values.size < expectedEntries) {
            throw IllegalArgumentException("ملف .cube ناقص (الموجود ${values.size / 3} نقطة من أصل ${lutSize * lutSize * lutSize})")
        }

        val scaleR = (domainMax[0] - domainMin[0]).takeIf { it > 0.0001f } ?: 1f
        val scaleG = (domainMax[1] - domainMin[1]).takeIf { it > 0.0001f } ?: 1f
        val scaleB = (domainMax[2] - domainMin[2]).takeIf { it > 0.0001f } ?: 1f

        val bytes = ByteArray(expectedEntries)
        var i = 0
        while (i < expectedEntries) {
            val rn = ((values[i] - domainMin[0]) / scaleR).coerceIn(0f, 1f)
            val gn = ((values[i + 1] - domainMin[1]) / scaleG).coerceIn(0f, 1f)
            val bn = ((values[i + 2] - domainMin[2]) / scaleB).coerceIn(0f, 1f)
            bytes[i] = (rn * 255f + 0.5f).toInt().toByte()
            bytes[i + 1] = (gn * 255f + 0.5f).toInt().toByte()
            bytes[i + 2] = (bn * 255f + 0.5f).toInt().toByte()
            i += 3
        }

        return CustomLutInfo(
            name = title?.takeIf { it.isNotBlank() } ?: displayName.removeSuffix(".cube"),
            size = lutSize,
            rgbBytes = bytes,
        )
    }

    private fun resolveFileName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                return cursor.getString(idx) ?: "Custom LUT"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "Custom LUT"
    }
}
