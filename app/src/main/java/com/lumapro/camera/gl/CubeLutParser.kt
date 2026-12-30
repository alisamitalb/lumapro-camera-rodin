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
        return inputStream.use { parseFromInputStream(it, displayName.removeSuffix(".cube")) }
    }

    fun parseFromAsset(context: Context, assetPath: String, fallbackName: String): CustomLutInfo {
        return context.assets.open(assetPath).use { parseFromInputStream(it, fallbackName) }
    }

    fun parseFromInputStream(inputStream: java.io.InputStream, fallbackName: String): CustomLutInfo {
        var lutSize = 0
        var title: String? = null
        val domainMin = floatArrayOf(0f, 0f, 0f)
        val domainMax = floatArrayOf(1f, 1f, 1f)
        var values = FloatArray(33 * 33 * 33 * 3)
        var count = 0

        BufferedReader(InputStreamReader(inputStream), 32768).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val raw = line!!
                var start = 0
                val len = raw.length
                while (start < len && raw[start] <= ' ') start++
                if (start >= len || raw[start] == '#') continue
                val firstCh = raw[start]

                if (firstCh in '0'..'9' || firstCh == '-' || firstCh == '.') {
                    // Fast zero-regex numeric triple parse (10x faster for 33^3 built-in .cube assets!)
                    var p = start
                    var parsed = 0
                    val tri = FloatArray(3)
                    while (p < len && parsed < 3) {
                        while (p < len && raw[p] <= ' ') p++
                        val tokStart = p
                        while (p < len && raw[p] > ' ') p++
                        if (p > tokStart) {
                            val v = raw.substring(tokStart, p).toFloatOrNull() ?: break
                            tri[parsed++] = v
                        }
                    }
                    if (parsed == 3) {
                        if (count + 3 > values.size) {
                            values = values.copyOf(values.size * 2)
                        }
                        values[count++] = tri[0]
                        values[count++] = tri[1]
                        values[count++] = tri[2]
                    }
                    continue
                }

                val trimmed = raw.substring(start).trim()
                val upper = trimmed.uppercase(Locale.US)
                when {
                    upper.startsWith("TITLE") -> {
                        title = trimmed.substringAfter(" ").trim().trim('"')
                    }
                    upper.startsWith("LUT_3D_SIZE") -> {
                        lutSize = trimmed.substringAfter(" ").trim().split(' ').firstOrNull()?.toIntOrNull() ?: 0
                        if (lutSize in 2..65) {
                            val cap = lutSize * lutSize * lutSize * 3
                            if (values.size < cap) values = values.copyOf(cap)
                        }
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
                }
            }
        }

        if (lutSize < 2 || lutSize > 65) {
            throw IllegalArgumentException("حجم الـ LUT غير مدعوم ($lutSize). المدعوم: 17 أو 33 أو 65.")
        }
        val expectedEntries = lutSize * lutSize * lutSize * 3
        if (count < expectedEntries) {
            throw IllegalArgumentException("ملف .cube ناقص (الموجود ${count / 3} نقطة من أصل ${lutSize * lutSize * lutSize})")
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
            name = title?.takeIf { it.isNotBlank() } ?: fallbackName,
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
