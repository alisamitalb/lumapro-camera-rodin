package com.lumapro.camera.gl

import android.content.Context
import com.lumapro.camera.model.ColorPreset
import com.lumapro.camera.model.CustomLutInfo
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory cache of baked 33x33x33 `.cube` 3D LUT assets for optical film & camera presets
 * (Leica Authentic, Leica Vibrant, Leica BW Natural, Leica BW HC, ZEL/Zeiss, iPhone Pro,
 * Sony S-Cinetone, Kodak Portra 400, Fuji Classic Chrome).
 *
 * Shared across BOTH OpenGL ES 3.0 live preview/video (`CinemaGlEngine`) AND Vulkan 1.3 Compute
 * stills (`VulkanComputeEngine`) so preview and final 50MP capture match 1:1.
 */
object BuiltInLutRegistry {
    private val cache = ConcurrentHashMap<ColorPreset, CustomLutInfo>()

    fun loadForPreset(context: Context, preset: ColorPreset): CustomLutInfo? {
        val assetPath = preset.assetLutPath ?: return null
        cache[preset]?.let { return it }
        return try {
            val parsed = CubeLutParser.parseFromAsset(context.applicationContext, assetPath, preset.shortName)
            cache[preset] = parsed
            parsed
        } catch (_: Throwable) {
            null
        }
    }
}
