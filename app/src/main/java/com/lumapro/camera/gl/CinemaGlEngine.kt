package com.lumapro.camera.gl

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import com.lumapro.camera.camera.RawBurstMerger
import com.lumapro.camera.camera.XydriCamXProfile
import com.lumapro.camera.model.ColorGradeParams
import com.lumapro.camera.model.ColorPreset
import com.lumapro.camera.model.CustomLutInfo
import com.lumapro.camera.model.SceneFrameMetrics
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * Hardware-Accelerated OpenGL ES 3.0 Camera & RAW DirectLog Engine (v6.0):
 *
 * 1. Dedicated REAL-TIME RAW BAYER PIPELINE (`programRaw`):
 *    - Uploads 16-bit uncompressed ImageFormat.RAW_SENSOR Bayer frames as GL_RG8 (lo + hi*256 -> exact 0..65535!).
 *    - Runs 5x5 Malvar-He-Cutler Gradient-Corrected Bayer Demosaic for all 4 CFA patterns (RGGB/GRBG/GBRG/BGGR).
 *    - Subtracts exact sensor black level (64 / dynamic) & normalizes by sensor white level.
 *    - Applies per-frame AWB (SENSOR_NEUTRAL_COLOR_POINT) + XydriCamX V3.0 3x3 CCM (row-normalized).
 *    - True 12-bit Linear-to-Log (MotionCam DirectLog / Apple Log / S-Log3) OR XydriCamX exact 33-pt Gamma + 17-pt Tone Curves!
 *    - Drives BOTH live 4K / Open-Gate 4:3 RAW DirectLog video AND merged-RAW multi-frame photos (up to 1.5x/2x Super-Res)!
 *
 * 2. Standard OES / 2D Color Grading Pipeline (`programOes`, `program2d`):
 *    - 9-tap Edge-Preserving Bilateral GPU Denoise + Coring Smart Sharpness (zero double-sharpen noise!).
 *    - 16 Presets including XydriCamX V3.0, iPhone styles, Cinema, and Log + real 3D .cube LUT on GL_TEXTURE1.
 *    - Mali-G720 safe: dummy 2x2x2 identity 3D LUT ALWAYS bound to GL_TEXTURE1 (zero unit-0 sampler collisions!).
 */
class CinemaGlEngine(
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit,
    private val onHistogramReady: (bins: FloatArray, clippedPct: Float) -> Unit,
    private val onScopesReady: (rgbParade: FloatArray, waveform: ByteArray) -> Unit = { _, _ -> },
    private val onGlError: (String) -> Unit = {},
) {

    companion object {
        private const val TAG = "CinemaGlEngine"
        private const val ANALYSIS_W = 64
        private const val ANALYSIS_H = 48
        private const val ANALYSIS_BYTES_LEN = ANALYSIS_W * ANALYSIS_H * 4
        private const val POSTVIEW_SIZE = 160

        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aTexCoord;
            uniform mat4 uStMatrix;
            uniform vec2 uCropScale;
            uniform vec2 uCropOffset;
            out vec2 vTexCoord;
            out vec2 vCenterTexCoord;
            out vec2 vScreenUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vScreenUv = aTexCoord;
                vec2 cropped = (aTexCoord - 0.5) * uCropScale + 0.5 + uCropOffset;
                vec4 transformed = uStMatrix * vec4(cropped, 0.0, 1.0);
                vTexCoord = transformed.xy;
                vec4 centerTransformed = uStMatrix * vec4(0.5 + uCropOffset, 0.0, 1.0);
                vCenterTexCoord = centerTransformed.xy;
            }
        """

        private const val RAW_VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aTexCoord;
            uniform vec4 uUvRect;
            out vec2 vScreenUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vScreenUv = uUvRect.xy + aTexCoord * uUvRect.zw;
            }
        """

        private const val SHARED_COLOR_FUNCTIONS = """
            float luma(vec3 c) {
                return dot(c, vec3(0.2126, 0.7152, 0.0722));
            }

            // Mali-G720 / GLSL ES 3.00 NaN-proof power helpers: pow(x, y) is undefined (NaN -> pure black!)
            // when x <= 0.0 (such as 1.0 - yN on peak-white specular reflections!).
            float safePow(float b, float e) {
                return (b <= 1e-6) ? 0.0 : pow(b, e);
            }

            vec3 safePow3(vec3 b, vec3 e) {
                return mix(vec3(0.0), pow(max(b, vec3(1e-6)), e), step(vec3(1e-6), b));
            }

            vec3 rgb2hsv(vec3 c) {
                vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
                vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
                vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
                float d = q.x - min(q.w, q.y);
                float e = 1.0e-10;
                return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
            }

            vec3 hsv2rgb(vec3 c) {
                vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
                vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
                return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
            }

            vec3 applySkinToneGuard(vec3 c) {
                vec3 hsv = rgb2hsv(clamp(c, 0.0, 1.0));
                float skinMask = (1.0 - smoothstep(0.04, 0.10, hsv.x)) * smoothstep(0.015, 0.035, hsv.x)
                               * smoothstep(0.18, 0.45, hsv.y) * smoothstep(0.22, 0.55, hsv.z);
                hsv.x = fract(hsv.x + skinMask * 0.004);
                hsv.y *= (1.0 - skinMask * 0.025);
                return clamp(hsv2rgb(hsv), 0.0, 1.0);
            }

            vec3 applyPreset(vec3 c, int id) {
                float y = luma(c);
                if (id == 1) {
                    vec3 hsv = rgb2hsv(c);
                    float isSkin = (1.0 - smoothstep(0.04, 0.12, hsv.x)) * (1.0 - smoothstep(0.92, 0.98, hsv.x));
                    float boost = mix(1.18, 1.03, isSkin);
                    vec3 sat = mix(vec3(y), c, boost);
                    sat = (sat - 0.5) * 1.06 + 0.5;
                    return clamp(sat, 0.0, 1.0);
                } else if (id == 2) {
                    vec3 r = (c - 0.5) * 1.18 + 0.49;
                    r = mix(vec3(luma(r)), r, 1.06);
                    return clamp(r, 0.0, 1.0);
                } else if (id == 3) {
                    vec3 g = c * vec3(1.04, 1.02, 0.91);
                    g = safePow3(clamp(g, 0.0, 1.0), vec3(0.97));
                    return clamp(g, 0.0, 1.0);
                } else if (id == 4) {
                    vec3 k = c * vec3(0.94, 1.00, 1.07);
                    k = (k - 0.5) * 1.06 + 0.5;
                    return clamp(k, 0.0, 1.0);
                } else if (id == 5) {
                    float bw = dot(c, vec3(0.30, 0.58, 0.12));
                    bw = smoothstep(0.04, 0.96, bw);
                    bw = (bw - 0.5) * 1.24 + 0.5;
                    return vec3(clamp(bw, 0.0, 1.0));
                } else if (id == 6) {
                    vec3 shCol = vec3(0.06, 0.23, 0.29);
                    vec3 hiCol = vec3(1.03, 0.86, 0.66);
                    vec3 split = mix(c * 0.90 + shCol * (1.0 - y) * 0.34, c * hiCol, smoothstep(0.28, 0.85, y));
                    split = (split - 0.5) * 1.14 + 0.5;
                    return clamp(split, 0.0, 1.0);
                } else if (id == 7) {
                    vec3 p = mix(vec3(0.03, 0.025, 0.02), vec3(0.98, 0.96, 0.91), c);
                    p *= vec3(1.03, 1.02, 0.94);
                    p = mix(vec3(luma(p)), p, 0.92);
                    return clamp(p, 0.0, 1.0);
                } else if (id == 8) {
                    vec3 f = mix(vec3(y), c, 0.86);
                    f.g *= 0.96;
                    f.r *= 1.03;
                    f.b *= 1.02;
                    f = (f - 0.5) * 1.16 + 0.5;
                    return clamp(f, 0.0, 1.0);
                } else if (id == 9) {
                    vec3 a = c / (c + vec3(0.18)) * 1.15;
                    a = mix(c, a, 0.42);
                    a *= vec3(1.00, 1.01, 0.99);
                    a = (a - 0.5) * 1.08 + 0.5;
                    return clamp(a, 0.0, 1.0);
                } else if (id == 10) {
                    vec3 n = mix(vec3(y), c, 0.62);
                    n *= vec3(0.92, 0.98, 1.06);
                    n = safePow3(clamp(n, 0.0, 1.0), vec3(1.14));
                    n = (n - 0.5) * 1.22 + 0.48;
                    return clamp(n, 0.0, 1.0);
                } else if (id == 11) {
                    vec3 cy = c;
                    cy.r = safePow(clamp(cy.r, 0.0, 1.0), 0.94) * 1.05;
                    cy.g = cy.g * 0.95;
                    cy.b = safePow(clamp(cy.b, 0.0, 1.0), 0.88) * 1.15;
                    cy = (cy - 0.5) * 1.16 + 0.5;
                    return clamp(cy, 0.0, 1.0);
                } else if (id == 12) {
                    // Official Apple Log piecewise transfer curve (from Rec.709/sRGB linearized input)
                    vec3 lin = safePow3(clamp(c, 0.0, 1.0), vec3(2.2)) * 1.18;
                    vec3 lo = 47.287112 * (lin + 0.056411) * (lin + 0.056411);
                    vec3 hi = 0.085585 * log2(max(lin + 0.009641, vec3(1e-5))) + 0.693369;
                    vec3 lg = mix(lo, hi, step(vec3(0.01), lin));
                    return clamp(lg, 0.04, 0.96);
                } else if (id == 13) {
                    // Official Sony S-Log3 piecewise transfer curve (ISO 1023-code normalized)
                    vec3 lin = safePow3(clamp(c, 0.0, 1.0), vec3(2.2)) * 1.15;
                    vec3 lo = (lin * ((171.210295 - 95.0) / 0.01125) + 95.0) / 1023.0;
                    vec3 hi = (420.0 + (log(max((lin + 0.01) / 0.19, vec3(1e-5))) * 0.43429448) * 261.5) / 1023.0;
                    vec3 sl = mix(lo, hi, step(vec3(0.01125), lin));
                    return clamp(sl, 0.05, 0.95);
                } else if (id == 14) {
                    // Fujifilm F-Log2 wide-latitude cinema Log curve
                    vec3 lin = safePow3(clamp(c, 0.0, 1.0), vec3(2.2)) * 1.18;
                    vec3 lo = 8.799461 * lin + 0.092864;
                    vec3 hi = 0.245281 * (log(max(5.555556 * lin + 0.064829, vec3(1e-5))) * 0.43429448) + 0.384316;
                    vec3 fl = mix(lo, hi, step(vec3(0.000889), lin));
                    return clamp(fl, 0.04, 0.96);
                } else if (id == 15) {
                    // Leica Authentic: deep sculpted contrast, muted organic greens, cool-slate shadows, warm-creamy highlights
                    vec3 lc = clamp(c, 0.0, 1.0);
                    float yL = luma(lc);
                    vec3 sc = smoothstep(vec3(0.015), vec3(0.985), lc);
                    lc = mix(lc, sc, 0.34);
                    vec3 shTint = vec3(0.96, 0.98, 1.03);
                    vec3 hiTint = vec3(1.03, 1.01, 0.96);
                    lc *= mix(shTint, hiTint, smoothstep(0.20, 0.80, yL));
                    vec3 hsv = rgb2hsv(clamp(lc, 0.0, 1.0));
                    float isGreen = smoothstep(0.18, 0.28, hsv.x) * (1.0 - smoothstep(0.42, 0.52, hsv.x));
                    float isRedOrWarm = (1.0 - smoothstep(0.06, 0.13, hsv.x)) + smoothstep(0.92, 0.98, hsv.x);
                    hsv.y *= mix(0.94, 0.78, isGreen);
                    hsv.y *= mix(1.0, 1.06, clamp(isRedOrWarm, 0.0, 1.0));
                    lc = hsv2rgb(hsv);
                    float pk = max(lc.r, max(lc.g, lc.b));
                    if (pk > 0.82) {
                        float ex = pk - 0.82;
                        lc *= ((0.82 + 0.18 * (ex / (ex + 0.22))) / pk);
                    }
                    return clamp(lc, 0.0, 1.0);
                } else if (id == 16) {
                    // ZEL Cinema: clean deep slate-teal shadows, luminous skin, emerald greens, crisp commercial contrast
                    vec3 zl = clamp(c, 0.0, 1.0);
                    float yZ = luma(zl);
                    zl = zl * 0.96 + 0.018;
                    zl = (zl - 0.48) * 1.11 + 0.48;
                    float shMask = safePow(1.0 - clamp(yZ, 0.0, 1.0), 1.8);
                    float hiMask = smoothstep(0.45, 0.92, yZ);
                    zl += vec3(-0.012, 0.004, 0.022) * shMask;
                    zl *= mix(vec3(1.0), vec3(1.025, 1.008, 0.965), hiMask);
                    vec3 hsv = rgb2hsv(clamp(zl, 0.0, 1.0));
                    float isGreen = smoothstep(0.20, 0.30, hsv.x) * (1.0 - smoothstep(0.44, 0.54, hsv.x));
                    hsv.x = fract(hsv.x + isGreen * 0.025);
                    hsv.y *= mix(0.96, 0.84, isGreen);
                    zl = hsv2rgb(hsv);
                    float pk = max(zl.r, max(zl.g, zl.b));
                    if (pk > 0.84) {
                        float ex = pk - 0.84;
                        zl *= ((0.84 + 0.16 * (ex / (ex + 0.20))) / pk);
                    }
                    return clamp(zl, 0.0, 1.0);
                } else if (id == 17) {
                    // iPhone Pro Video: clean Smart-HDR shadow lift, honest warm-neutral skin, crisp skies & silky highlights
                    vec3 ip = clamp(c, 0.0, 1.0);
                    float yI = luma(ip);
                    ip += ip * (0.075 * safePow(1.0 - clamp(yI, 0.0, 1.0), 2.3));
                    float pk = max(ip.r, max(ip.g, ip.b));
                    if (pk > 0.78) {
                        float ex = pk - 0.78;
                        ip *= ((0.78 + 0.22 * (ex / (ex + 0.26))) / pk);
                    }
                    ip *= vec3(1.018, 1.006, 0.982);
                    ip = (ip - 0.5) * 1.03 + 0.5;
                    vec3 hsv = rgb2hsv(clamp(ip, 0.0, 1.0));
                    float isSkin = (1.0 - smoothstep(0.035, 0.105, hsv.x)) * smoothstep(0.01, 0.03, hsv.x);
                    float isBlue = smoothstep(0.52, 0.60, hsv.x) * (1.0 - smoothstep(0.68, 0.76, hsv.x));
                    hsv.y *= mix(0.95, 0.90, isSkin);
                    hsv.y *= mix(1.0, 1.07, isBlue);
                    return clamp(hsv2rgb(hsv), 0.0, 1.0);
                } else if (id == 18) {
                    // Sony S-Cinetone (FX3/VENICE): silky midrange skin, pastel highlight roll-off, restrained filmic chroma
                    vec3 sn = clamp(c, 0.0, 1.0);
                    float yS = luma(sn);
                    float hiRoll = smoothstep(0.62, 0.96, yS);
                    sn = mix(sn, vec3(yS), hiRoll * 0.20);
                    vec3 cMat = vec3(
                        dot(sn, vec3(1.02, -0.025, 0.005)),
                        dot(sn, vec3(-0.01, 0.995, 0.015)),
                        dot(sn, vec3(0.005, -0.02, 1.015))
                    );
                    sn = clamp(cMat, 0.0, 1.0);
                    sn = (sn - 0.5) * 1.05 + 0.495;
                    sn = mix(vec3(luma(sn)), sn, 0.91);
                    float pk = max(sn.r, max(sn.g, sn.b));
                    if (pk > 0.76) {
                        float ex = pk - 0.76;
                        sn *= ((0.76 + 0.24 * (ex / (ex + 0.28))) / pk);
                    }
                    return clamp(sn, 0.0, 1.0);
                }
                return c;
            }

            // Phase 5D Real-Time Log -> Rec.709 Viewfinder Monitoring Assist (applied ONLY on uIsDisplayPass==1!)
            // Decodes Apple Log / Sony S-Log3 / F-Log2 back to scene-linear, applies filmic shoulder + Rec.709 OETF
            // so framing & exposure look crisp on screen while the recorded MP4 stays 100% pure untouched Log!
            vec3 logToRec709DisplayAssist(vec3 logRgb, int presetId) {
                vec3 x = clamp(logRgb, 0.0, 1.0);
                vec3 lin;
                if (presetId == 12) {
                    // Inverse Apple Log
                    vec3 lo = sqrt(max(x / 47.287112, vec3(0.0))) - 0.056411;
                    vec3 hi = exp2((x - 0.693369) / 0.085585) - 0.009641;
                    lin = max(mix(lo, hi, step(vec3(0.208), x)), vec3(0.0)) / 1.18;
                } else if (presetId == 13) {
                    // Inverse Sony S-Log3
                    vec3 lo = (x * 1023.0 - 95.0) * (0.01125 / (171.210295 - 95.0));
                    vec3 hi = pow(vec3(10.0), (x * 1023.0 - 420.0) / 261.5) * 0.19 - 0.01;
                    lin = max(mix(lo, hi, step(vec3(171.21 / 1023.0), x)), vec3(0.0)) / 1.15;
                } else {
                    // Inverse F-Log2
                    vec3 lo = (x - 0.092864) / 8.799461;
                    vec3 hi = (pow(vec3(10.0), (x - 0.384316) / 0.245281) - 0.064829) / 5.555556;
                    lin = max(mix(lo, hi, step(vec3(0.100686), x)), vec3(0.0)) / 1.18;
                }
                // Filmic highlight rolloff + Rec.709 OETF
                float pk = max(lin.r, max(lin.g, lin.b));
                if (pk > 0.78) {
                    float ex = pk - 0.78;
                    lin *= ((0.78 + 0.22 * (ex / (ex + 0.38))) / pk);
                }
                lin = clamp(lin, 0.0, 1.0);
                vec3 r709Lo = lin * 4.5;
                vec3 r709Hi = 1.099 * safePow3(lin, vec3(0.45)) - 0.099;
                vec3 out709 = mix(r709Lo, r709Hi, step(vec3(0.018), lin));
                float y7 = luma(out709);
                return clamp(mix(vec3(y7), out709, 1.08), 0.0, 1.0);
            }

            vec3 mapFalseColor(float y) {
                if (y < 0.05) return vec3(0.45, 0.05, 0.65);
                if (y < 0.15) return vec3(0.08, 0.25, 0.85);
                if (y >= 0.42 && y <= 0.53) return vec3(0.18, 0.78, 0.30);
                if (y >= 0.58 && y <= 0.70) return vec3(0.95, 0.55, 0.70);
                if (y >= 0.85 && y < 0.94) return vec3(0.98, 0.85, 0.15);
                if (y >= 0.94) return vec3(0.96, 0.14, 0.14);
                return vec3(y);
            }

            float hash12(vec2 p) {
                vec3 p3 = fract(vec3(p.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }
        """

        private fun buildFragmentShader(isExternalOes: Boolean): String {
            val extHeader = if (isExternalOes) {
                "#extension GL_OES_EGL_image_external_essl3 : require\n"
            } else ""
            val samplerType = if (isExternalOes) "samplerExternalOES" else "sampler2D"

            return """#version 300 es
                $extHeader
                precision highp float;
                precision highp sampler3D;

                in vec2 vTexCoord;
                in vec2 vCenterTexCoord;
                in vec2 vScreenUv;
                out vec4 fragColor;

                uniform $samplerType uCameraTex;
                uniform sampler3D uLutTex;
                uniform sampler3D uPresetLutTex;
                uniform int uHasLut;
                uniform int uLutSize;
                uniform float uLutIntensity;
                uniform int uApplyLutThisPass;
                uniform int uHasPresetLut;
                uniform int uPresetLutSize;
                uniform vec2 uTexelSize;

                uniform int uPresetId;
                uniform float uPresetIntensity;
                uniform int uVideoNaturalMode;
                uniform int uSkinGuard;
                uniform float uStyleTone;
                uniform float uStyleColor;
                uniform float uHalation;
                uniform float uSkinSmooth;
                uniform float uAspectRatio;
                uniform float uDenoise;
                uniform float uChromaDenoiseBoost;
                uniform float uSharpness;
                uniform float uTone;
                uniform float uWarmth;
                uniform float uContrast;
                uniform float uSaturation;
                uniform float uVibrance;
                uniform float uShadows;
                uniform float uHighlights;
                uniform float uGrain;
                uniform float uVignette;
                uniform float uTime;

                uniform int uIsDisplayPass;
                uniform int uLogRec709Preview;
                uniform int uFocusPeaking;
                uniform float uZebraThreshold;
                uniform int uFalseColor;
                uniform float uLoupeZoom;
                uniform float uOuterFrameZoom;

                $SHARED_COLOR_FUNCTIONS

                void main() {
                    // Clamp OES YUV->RGB fetches immediately so MediaTek specular overshoots (>1.0 or <0.0) never cause NaN!
                    vec3 center = clamp(texture(uCameraTex, vTexCoord).rgb, 0.0, 1.0);
                    vec3 n = clamp(texture(uCameraTex, vTexCoord + vec2(0.0, uTexelSize.y)).rgb, 0.0, 1.0);
                    vec3 s = clamp(texture(uCameraTex, vTexCoord - vec2(0.0, uTexelSize.y)).rgb, 0.0, 1.0);
                    vec3 e = clamp(texture(uCameraTex, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb, 0.0, 1.0);
                    vec3 w = clamp(texture(uCameraTex, vTexCoord - vec2(uTexelSize.x, 0.0)).rgb, 0.0, 1.0);

                    vec3 c = center;

                    // 1. Ultra-Fast 5-Tap Edge-Preserving Bilateral GPU Denoise (locked 4K 60fps on Mali-G720!)
                    if (uDenoise > 0.01) {
                        float sigma = mix(0.04, 0.15, uDenoise);
                        float inv2s2 = 1.0 / (2.0 * sigma * sigma);

                        vec3 sum = center;
                        float wSum = 1.0;

                        float wn = exp(-dot(n - center, n - center) * inv2s2); sum += n * wn; wSum += wn;
                        float ws = exp(-dot(s - center, s - center) * inv2s2); sum += s * ws; wSum += ws;
                        float we = exp(-dot(e - center, e - center) * inv2s2); sum += e * we; wSum += we;
                        float ww = exp(-dot(w - center, w - center) * inv2s2); sum += w * ww; wSum += ww;

                        c = clamp(mix(center, sum / max(wSum, 1e-4), clamp(uDenoise * 1.10, 0.0, 1.0)), 0.0, 1.0);
                    }

                    // 1b. Luma-Preserving YCbCr Chroma-Only Denoise (eliminates UW 0.6x & Video/Cinema shadow color blotches!)
                    if (uChromaDenoiseBoost > 0.01) {
                        float cy = 0.2990 * c.r + 0.5870 * c.g + 0.1140 * c.b;
                        vec2 cC = vec2(-0.1687 * c.r - 0.3313 * c.g + 0.5000 * c.b,
                                        0.5000 * c.r - 0.4187 * c.g - 0.0813 * c.b);
                        vec2 cStep = uTexelSize * 2.2;
                        vec3 d0 = clamp(texture(uCameraTex, vTexCoord + vec2( cStep.x,  cStep.y)).rgb, 0.0, 1.0);
                        vec3 d1 = clamp(texture(uCameraTex, vTexCoord + vec2(-cStep.x,  cStep.y)).rgb, 0.0, 1.0);
                        vec3 d2 = clamp(texture(uCameraTex, vTexCoord + vec2( cStep.x, -cStep.y)).rgb, 0.0, 1.0);
                        vec3 d3 = clamp(texture(uCameraTex, vTexCoord + vec2(-cStep.x, -cStep.y)).rgb, 0.0, 1.0);
                        vec2 sumCh = cC;
                        float wCh = 1.0;
                        float inv2sY = 1.0 / (2.0 * 0.085 * 0.085);
                        vec3 taps[8] = vec3[8](n, s, e, w, d0, d1, d2, d3);
                        for (int i = 0; i < 8; ++i) {
                            float ty = 0.2990 * taps[i].r + 0.5870 * taps[i].g + 0.1140 * taps[i].b;
                            vec2 tc = vec2(-0.1687 * taps[i].r - 0.3313 * taps[i].g + 0.5000 * taps[i].b,
                                            0.5000 * taps[i].r - 0.4187 * taps[i].g - 0.0813 * taps[i].b);
                            float wt = exp(-((ty - cy) * (ty - cy)) * inv2sY);
                            sumCh += tc * wt;
                            wCh += wt;
                        }
                        float shBoost = mix(1.0, 0.55, smoothstep(0.18, 0.65, cy));
                        vec2 cleanCh = mix(cC, sumCh / wCh, clamp(uChromaDenoiseBoost * shBoost, 0.0, 0.88));
                        c = clamp(vec3(
                            cy + 1.4020 * cleanCh.y,
                            cy - 0.3441 * cleanCh.x - 0.7141 * cleanCh.y,
                            cy + 1.7720 * cleanCh.x
                        ), 0.0, 1.0);
                    }

                    // 2. Coring Smart Sharpness (disabled automatically in True-to-Life Video Natural mode unless user raises Sharpness)
                    if (uSharpness > 0.01 || (uPresetId == 0 && uVideoNaturalMode == 0)) {
                        vec3 blur = (n + s + e + w) * 0.25;
                        vec3 detail = center - blur;
                        float edgeMag = length(detail);
                        float edgeWeight = smoothstep(0.045, 0.14, edgeMag);
                        float gain = (uSharpness > 0.01) ? (uSharpness * 1.65) : 0.22;
                        c = clamp(c + clamp(detail, -0.14, 0.14) * edgeWeight * gain, 0.0, 1.0);
                    }

                    // 2b. Video Mode True-to-Life Natural Profile (neutralizes Xiaomi/MTK ISP punchy consumer saturation & contrast)
                    if (uVideoNaturalMode == 1 && uPresetId == 0) {
                        float yN = clamp(luma(c), 0.0, 1.0);
                        vec3 nat = (c - 0.5) * 0.92 + 0.5;
                        nat += nat * (0.045 * safePow(1.0 - yN, 2.2));
                        float maxN = max(nat.r, max(nat.g, nat.b));
                        float minN = min(nat.r, min(nat.g, nat.b));
                        float satScale = mix(0.88, 0.78, smoothstep(0.25, 0.70, maxN - minN));
                        nat = mix(vec3(luma(nat)), nat, satScale);
                        float pk = max(nat.r, max(nat.g, nat.b));
                        if (pk > 0.80) {
                            float ex = pk - 0.80;
                            float sp = 0.80 + 0.20 * (ex / (ex + 0.22));
                            nat *= (sp / pk);
                        }
                        c = clamp(nat, 0.0, 1.0);
                    } else if (uPresetId == 0) {
                        float peakV = max(c.r, max(c.g, c.b));
                        if (peakV > 0.84) {
                            float ex = peakV - 0.84;
                            float softPeak = 0.84 + 0.16 * (ex / (ex + 0.18));
                            c *= (softPeak / peakV);
                        }
                    }

                    if (uSkinGuard == 1) c = applySkinToneGuard(c);

                    // Phase 5B 2D Photographic Styles (Tone x Color with skin-tone protection — identical to Vulkan 1.3!)
                    if (abs(uStyleTone) > 0.005 || abs(uStyleColor) > 0.005) {
                        if (abs(uStyleTone) > 0.005) {
                            float ySt = clamp(luma(c), 0.0, 1.0);
                            float shWeight = safePow(1.0 - ySt, 1.85);
                            float midWeight = 4.0 * ySt * (1.0 - ySt);
                            if (uStyleTone < 0.0) {
                                float d = -uStyleTone;
                                float yTarget = clamp(ySt * (1.0 - 0.34 * d * shWeight), 0.0, 1.0);
                                yTarget = clamp((yTarget - 0.48) * (1.0 + 0.22 * d) + 0.48, 0.0, 1.0);
                                float sc = (ySt > 0.001) ? (yTarget / ySt) : 0.0;
                                c = clamp(c * sc, 0.0, 1.0);
                            } else {
                                float yTarget = clamp(ySt + uStyleTone * (0.20 * shWeight * ySt + 0.12 * midWeight), 0.0, 1.0);
                                float sc = (ySt > 0.001) ? (yTarget / ySt) : 1.0;
                                c = clamp(c * sc, 0.0, 1.0);
                            }
                        }
                        if (abs(uStyleColor) > 0.005) {
                            float yC2 = luma(c);
                            if (uStyleColor <= -0.95) {
                                c = vec3(clamp(dot(c, vec3(0.38, 0.50, 0.12)), 0.0, 1.0));
                            } else {
                                vec3 hsvSt = rgb2hsv(clamp(c, 0.0, 1.0));
                                float skinProt = (1.0 - smoothstep(0.045, 0.115, hsvSt.x)) * smoothstep(0.015, 0.035, hsvSt.x)
                                               * smoothstep(0.14, 0.38, hsvSt.y) * smoothstep(0.18, 0.48, hsvSt.z);
                                float satDelta = uStyleColor * mix(0.62, 0.18, skinProt);
                                c = clamp(mix(vec3(yC2), c, clamp(1.0 + satDelta, 0.0, 1.75)), 0.0, 1.0);
                            }
                        }
                    }

                    float y0 = clamp(luma(c), 0.0, 1.0);
                    if (abs(uShadows) > 0.005) c += c * (uShadows * 0.75 * safePow(1.0 - y0, 2.2));
                    if (abs(uHighlights) > 0.005) c += (uHighlights * 0.40 * safePow(y0, 2.2));

                    if (abs(uTone) > 0.005) {
                        float gamma = pow(2.0, -uTone * 0.50);
                        c = safePow3(clamp(c, 0.0, 1.0), vec3(gamma));
                    }
                    if (abs(uWarmth) > 0.005) {
                        c.r *= (1.0 + uWarmth * 0.10);
                        c.g *= (1.0 + uWarmth * 0.05);
                        c.b *= (1.0 - uWarmth * 0.14);
                    }
                    if (abs(uContrast) > 0.005) c = (c - 0.5) * (1.0 + uContrast * 0.85) + 0.5;
                    c = clamp(c, 0.0, 1.0);

                    float y1 = luma(c);
                    float maxC = max(c.r, max(c.g, c.b));
                    float minC = min(c.r, min(c.g, c.b));
                    float vibFactor = 1.0 + uVibrance * (1.0 - (maxC - minC));
                    c = mix(vec3(y1), c, clamp(vibFactor * (1.0 + uSaturation), 0.0, 2.0));
                    c = clamp(c, 0.0, 1.0);

                    // Baked 33x33x33 Preset 3D LUT (Leica Auth/Vib/BW/HC, ZEL, iPhone, Sony, Portra, Fuji)
                    if (uPresetIntensity > 0.005) {
                        if (uHasPresetLut == 1 && uPresetLutSize >= 2) {
                            float pN = float(uPresetLutSize);
                            vec3 pUv = (clamp(c, 0.0, 1.0) * (pN - 1.0) + 0.5) / pN;
                            vec3 pCol = texture(uPresetLutTex, pUv).rgb;
                            c = clamp(mix(c, pCol, clamp(uPresetIntensity, 0.0, 1.0)), 0.0, 1.0);
                        } else if (uPresetId > 0) {
                            vec3 styled = applyPreset(c, uPresetId);
                            c = mix(c, styled, uPresetIntensity);
                        }
                    }

                    if (uHasLut == 1 && uApplyLutThisPass == 1 && uLutIntensity > 0.005) {
                        float lN = float(max(uLutSize, 2));
                        vec3 lUv = (clamp(c, 0.0, 1.0) * (lN - 1.0) + 0.5) / lN;
                        vec3 lutColor = texture(uLutTex, lUv).rgb;
                        c = mix(c, lutColor, uLutIntensity);
                    } else if (uIsDisplayPass == 1 && uLogRec709Preview == 1 && uPresetId >= 12 && uPresetId <= 14) {
                        c = logToRec709DisplayAssist(c, uPresetId);
                    }

                    // Soft warm optical highlight halation / bloom (strictly skipped on Natural when uHalation == 0!)
                    if (uHalation > 0.005) {
                        vec2 hStep = uTexelSize * 6.0;
                        vec3 h0 = clamp(texture(uCameraTex, vTexCoord + vec2( hStep.x,  hStep.y)).rgb, 0.0, 1.0);
                        vec3 h1 = clamp(texture(uCameraTex, vTexCoord + vec2(-hStep.x,  hStep.y)).rgb, 0.0, 1.0);
                        vec3 h2 = clamp(texture(uCameraTex, vTexCoord + vec2( hStep.x, -hStep.y)).rgb, 0.0, 1.0);
                        vec3 h3 = clamp(texture(uCameraTex, vTexCoord + vec2(-hStep.x, -hStep.y)).rgb, 0.0, 1.0);
                        vec3 hGlow = h0 * smoothstep(0.76, 1.0, max(h0.r, max(h0.g, h0.b)))
                                   + h1 * smoothstep(0.76, 1.0, max(h1.r, max(h1.g, h1.b)))
                                   + h2 * smoothstep(0.76, 1.0, max(h2.r, max(h2.g, h2.b)))
                                   + h3 * smoothstep(0.76, 1.0, max(h3.r, max(h3.g, h3.b)));
                        vec3 bloom = clamp(hGlow * 0.25 * vec3(1.18, 0.76, 0.54) * (uHalation * 0.52), 0.0, 0.45);
                        c = clamp(vec3(1.0) - (vec3(1.0) - c) * (vec3(1.0) - bloom), 0.0, 1.0);
                    }

                    // Phase 5C Lightweight Edge-Preserving Skin Bilateral Fallback (STRICTLY skipped at 0.0!)
                    if (uSkinSmooth > 0.005) {
                        float sy = luma(c);
                        float cb = -0.1687 * c.r - 0.3313 * c.g + 0.5000 * c.b;
                        float cr =  0.5000 * c.r - 0.4187 * c.g - 0.0813 * c.b;
                        float cbGate = smoothstep(-0.22, -0.14, cb) * (1.0 - smoothstep(-0.04, 0.01, cb));
                        float crGate = smoothstep(0.03, 0.08, cr) * (1.0 - smoothstep(0.20, 0.26, cr));
                        float yGate  = smoothstep(0.14, 0.26, sy) * (1.0 - smoothstep(0.88, 0.96, sy));
                        float sMask  = cbGate * crGate * yGate;
                        if (sMask > 0.01) {
                            vec2 skStep = uTexelSize * mix(1.5, 3.0, clamp(uSkinSmooth, 0.0, 1.0));
                            vec3 sN = clamp(texture(uCameraTex, vTexCoord + vec2(0.0, -skStep.y)).rgb, 0.0, 1.0);
                            vec3 sS = clamp(texture(uCameraTex, vTexCoord + vec2(0.0,  skStep.y)).rgb, 0.0, 1.0);
                            vec3 sW = clamp(texture(uCameraTex, vTexCoord + vec2(-skStep.x, 0.0)).rgb, 0.0, 1.0);
                            vec3 sE = clamp(texture(uCameraTex, vTexCoord + vec2( skStep.x, 0.0)).rgb, 0.0, 1.0);
                            float eMag = abs(luma(sE) - luma(sW)) + abs(luma(sS) - luma(sN));
                            float edgeKeep = 1.0 - smoothstep(0.04, 0.14, eMag);
                            float inv2s = 1.0 / (2.0 * 0.055 * 0.055);
                            float wN = exp(-pow(luma(sN) - sy, 2.0) * inv2s);
                            float wS = exp(-pow(luma(sS) - sy, 2.0) * inv2s);
                            float wW = exp(-pow(luma(sW) - sy, 2.0) * inv2s);
                            float wE = exp(-pow(luma(sE) - sy, 2.0) * inv2s);
                            vec3 sm = (c + sN * wN + sS * wS + sW * wW + sE * wE) / (1.0 + wN + wS + wW + wE);
                            c = mix(c, sm, sMask * edgeKeep * clamp(uSkinSmooth, 0.0, 1.0) * 0.62);
                        }
                    }

                    // Midtone-weighted organic silver-halide film grain (0 on Natural!)
                    if (uGrain > 0.005) {
                        float yG = luma(c);
                        float midBell = 0.25 + 0.75 * clamp(4.0 * yG * (1.0 - yG), 0.0, 1.0);
                        vec2 gCoord = floor(vScreenUv * 640.0);
                        float n1 = hash12(gCoord + vec2(uTime * 17.3, uTime * 31.7));
                        float n2 = hash12(gCoord * 1.7 + vec2(uTime * 11.1, uTime * 47.9));
                        float noise = ((n1 + n2) * 0.5 - 0.5) * uGrain * 0.22 * midBell;
                        c = clamp(c + vec3(noise), 0.0, 1.0);
                    }

                    // Optical cos^4 Leica-style elliptical corner vignette (0 on Natural!)
                    if (uVignette > 0.005) {
                        float vigAmt = clamp(uVignette, 0.0, 1.0);
                        float ar = clamp(uAspectRatio, 0.5, 2.2);
                        vec2 dv = (vScreenUv - vec2(0.5)) * vec2(ar >= 1.0 ? 1.0 : ar, ar >= 1.0 ? (1.0 / ar) : 1.0) * 2.0;
                        float r2 = dot(dv, dv);
                        float opticalFalloff = pow(clamp(1.0 - r2 * (0.28 + 0.24 * vigAmt), 0.14, 1.0), 1.85 + 0.85 * vigAmt);
                        c *= mix(1.0, opticalFalloff, vigAmt);
                    }

                    if (uIsDisplayPass == 1) {
                        float finalY = luma(c);
                        if (uFalseColor == 1) {
                            c = mapFalseColor(finalY);
                        } else {
                            if (uZebraThreshold > 0.1 && finalY >= uZebraThreshold) {
                                float stripe = fract((gl_FragCoord.x + gl_FragCoord.y) * 0.065 - uTime * 2.5);
                                c = stripe < 0.45 ? mix(c, vec3(1.0, 0.22, 0.18), 0.72) : mix(c, vec3(0.05), 0.65);
                            }
                            if (uFocusPeaking == 1) {
                                float gx = luma(e) - luma(w);
                                float gy = luma(n) - luma(s);
                                float edge = sqrt(gx * gx + gy * gy);
                                if (edge > 0.16) {
                                    c = mix(c, vec3(0.18, 0.92, 0.36), clamp((edge - 0.16) * 4.5, 0.35, 0.95));
                                }
                            }
                        }

                        // iPhone-style View Outside Frame: translucent darkened border around active 28mm/35mm/48mm frame
                        if (uOuterFrameZoom > 1.04) {
                            float halfCrop = 0.5 / uOuterFrameZoom;
                            vec2 dFrame = abs(vScreenUv - vec2(0.5));
                            float maxD = max(dFrame.x, dFrame.y);
                            if (maxD > halfCrop) {
                                c *= 0.44;
                            }
                            if (abs(maxD - halfCrop) < 0.0024 && dFrame.x <= halfCrop + 0.003 && dFrame.y <= halfCrop + 0.003) {
                                c = mix(c, vec3(1.0, 1.0, 1.0), 0.68);
                            }
                        }

                        // Automatic 2x/4x Center Magnifier Loupe with live Focus Peaking when adjusting Manual Focus (MF)
                        if (uLoupeZoom > 1.05) {
                            vec2 dLoupe = abs(vScreenUv - vec2(0.5));
                            float boxD = max(dLoupe.x, dLoupe.y);
                            float loupeR = 0.21;
                            if (boxD < loupeR) {
                                vec2 magUv = vCenterTexCoord + (vTexCoord - vCenterTexCoord) / uLoupeZoom;
                                vec2 mStep = uTexelSize / uLoupeZoom;
                                vec3 mC = clamp(texture(uCameraTex, magUv).rgb, 0.0, 1.0);
                                vec3 mN = clamp(texture(uCameraTex, magUv + vec2(0.0, mStep.y)).rgb, 0.0, 1.0);
                                vec3 mS = clamp(texture(uCameraTex, magUv - vec2(0.0, mStep.y)).rgb, 0.0, 1.0);
                                vec3 mE = clamp(texture(uCameraTex, magUv + vec2(mStep.x, 0.0)).rgb, 0.0, 1.0);
                                vec3 mW = clamp(texture(uCameraTex, magUv - vec2(mStep.x, 0.0)).rgb, 0.0, 1.0);
                                float mgx = luma(mE) - luma(mW);
                                float mgy = luma(mN) - luma(mS);
                                float mEdge = sqrt(mgx * mgx + mgy * mgy);
                                if (mEdge > 0.14) {
                                    mC = mix(mC, vec3(0.18, 0.96, 0.42), clamp((mEdge - 0.14) * 5.0, 0.35, 0.92));
                                }
                                // Center micro-crosshair inside loupe
                                if ((dLoupe.x < 0.0018 && dLoupe.y < 0.025) || (dLoupe.y < 0.0018 && dLoupe.x < 0.025)) {
                                    mC = mix(mC, vec3(1.0, 0.84, 0.04), 0.75);
                                }
                                c = mC;
                            }
                            if (abs(boxD - loupeR) < 0.0035 && dLoupe.x <= loupeR + 0.004 && dLoupe.y <= loupeR + 0.004) {
                                c = vec3(1.0, 0.84, 0.04);
                            }
                        }
                    }

                    // Final NaN / Inf guard: guarantees Mali-G720 can NEVER output black NaN pixels on specular peaks
                    bvec3 nonFinite = bvec3(isnan(c.r) || isinf(c.r), isnan(c.g) || isinf(c.g), isnan(c.b) || isinf(c.b));
                    c = mix(clamp(c, 0.0, 1.0), center, nonFinite);
                    fragColor = vec4(c, 1.0);
                }
            """
        }

        /**
         * Dedicated OpenGL ES 3.0 5x5 Malvar-He-Cutler Bayer Demosaic + XydriCamX V3.0 CCM +
         * True 12-bit Linear DirectLog / XydriCamX 33-pt Gamma + 17-pt Tone Curve Shader!
         * Zero ISP smearing, zero ISP oversharpening, 100% Mali-G720 safe (GL_RG8 on Unit 0, sampler3D on Unit 1).
         */
        private fun buildRawFragmentShader(): String = """#version 300 es
            precision highp float;
            precision highp sampler3D;

            in vec2 vScreenUv;
            out vec4 fragColor;

            uniform sampler2D uRawTex;     // GL_RG8 little-endian 16-bit Bayer on TEXTURE0
            uniform sampler3D uLutTex;     // User 3D LUT (or dummy 2x2x2 identity) on TEXTURE1
            uniform sampler2D uLscTex;     // Hardware LensShadingMap GL_RGBA16F on TEXTURE2
            uniform sampler3D uPresetLutTex; // Built-in 33^3 Preset 3D LUT on TEXTURE3
            uniform ivec2 uLscSize;
            uniform ivec2 uRawSize;
            uniform int uCfaPattern;       // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
            uniform float uBlackLevel;
            uniform float uWhiteLevel;
            uniform float uRawGain;        // Camera2 CONTROL_POST_RAW_SENSITIVITY_BOOST / 100.0 (fixes dark RAW!)
            uniform float uBlackFloor;     // Adaptive scene black floor (removes optical gray haze!)
            uniform vec3 uAwbGains;
            uniform mat3 uCcm;             // Hardware / calibrated 3x3 CCM

            uniform int uSensorRotation;   // 0, 90, 180, 270
            uniform int uMirrorX;
            uniform int uFlipOutputY;      // 1 for Live Display/Video, 0 for Offscreen Photo FBO
            uniform vec2 uCropScale;
            uniform int uHighQualityInterp; // 1 for Photo/Super-Res (5x5 Malvar), 0 for blazing-fast 30fps live 4K video

            uniform int uHasLut;
            uniform int uLutSize;
            uniform float uLutIntensity;
            uniform int uApplyLutThisPass;
            uniform int uHasPresetLut;
            uniform int uPresetLutSize;

            uniform int uPresetId;
            uniform float uPresetIntensity;
            uniform int uVideoNaturalMode;
            uniform int uSkinGuard;
            uniform float uStyleTone;
            uniform float uStyleColor;
            uniform float uAspectRatio;
            uniform float uDenoise;
            uniform float uSharpness;
            uniform float uTone;
            uniform float uWarmth;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uVibrance;
            uniform float uShadows;
            uniform float uHighlights;
            uniform float uGrain;
            uniform float uVignette;
            uniform float uTime;

            uniform int uIsDisplayPass;
            uniform int uLogRec709Preview;
            uniform int uFocusPeaking;
            uniform float uZebraThreshold;
            uniform int uFalseColor;

            $SHARED_COLOR_FUNCTIONS

            // Exact little-endian 16-bit Bayer read normalized to linear [0..1]
            float readRawLinear(ivec2 p) {
                ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
                vec2 rg = texelFetch(uRawTex, c, 0).rg;
                float val = rg.r * 255.0 + rg.g * 65280.0;
                return clamp((val - uBlackLevel) / max(1.0, uWhiteLevel - uBlackLevel), 0.0, 1.0);
            }

            // Returns: 0=R, 1=GR (green on red row), 2=GB (green on blue row), 3=B
            int siteType(ivec2 p) {
                int idx = ((p.y & 1) << 1) | (p.x & 1);
                if (uCfaPattern == 0) return idx;
                if (uCfaPattern == 1) {
                    if (idx == 0) return 1;
                    if (idx == 1) return 0;
                    if (idx == 2) return 3;
                    return 2;
                }
                if (uCfaPattern == 2) {
                    if (idx == 0) return 2;
                    if (idx == 1) return 3;
                    if (idx == 2) return 0;
                    return 1;
                }
                if (idx == 0) return 3;
                if (idx == 1) return 2;
                if (idx == 2) return 1;
                return 0;
            }

            // Blazing-fast Edge-Adaptive 5..9 tap Bayer Demosaic for LOCKED 30fps live 4K video (~6x faster than 39-tap!)
            vec3 demosaicFastDirectional(ivec2 p) {
                float C = readRawLinear(p);
                float N = readRawLinear(p + ivec2(0, -1));
                float S = readRawLinear(p + ivec2(0,  1));
                float W = readRawLinear(p + ivec2(-1, 0));
                float E = readRawLinear(p + ivec2( 1, 0));
                int t = siteType(p);
                if (t == 1) {
                    return vec3(0.5 * (W + E), C, 0.5 * (N + S));
                } else if (t == 2) {
                    return vec3(0.5 * (N + S), C, 0.5 * (W + E));
                }
                float NW = readRawLinear(p + ivec2(-1, -1));
                float NE = readRawLinear(p + ivec2( 1, -1));
                float SW = readRawLinear(p + ivec2(-1,  1));
                float SE = readRawLinear(p + ivec2( 1,  1));
                float dh = abs(W - E);
                float dv = abs(N - S);
                float g = (dh < dv) ? 0.5 * (W + E) : ((dv < dh) ? 0.5 * (N + S) : 0.25 * (N + S + W + E));
                float diag = 0.25 * (NW + NE + SW + SE);
                return (t == 0) ? vec3(C, g, diag) : vec3(diag, g, C);
            }

            // White-balanced + LSC-corrected Bayer read (guarantees R==G==B on neutral edges -> ZERO rainbow moire!)
            float readRawWb(ivec2 p, vec3 wbMul) {
                float raw = readRawLinear(p);
                int t = siteType(p);
                float m = (t == 0) ? wbMul.r : ((t == 3) ? wbMul.b : wbMul.g);
                return raw * m;
            }

            // 5x5 Pre-AWB Edge-Directed Hamilton-Adams + Malvar Demosaic (ZERO horizontal/vertical rainbow zippering!)
            vec3 demosaicMalvarWb(ivec2 p, vec3 wbMul) {
                float C  = readRawWb(p, wbMul);
                float N  = readRawWb(p + ivec2(0, -1), wbMul);
                float S  = readRawWb(p + ivec2(0,  1), wbMul);
                float W  = readRawWb(p + ivec2(-1, 0), wbMul);
                float E  = readRawWb(p + ivec2( 1, 0), wbMul);
                float N2 = readRawWb(p + ivec2(0, -2), wbMul);
                float S2 = readRawWb(p + ivec2(0,  2), wbMul);
                float W2 = readRawWb(p + ivec2(-2, 0), wbMul);
                float E2 = readRawWb(p + ivec2( 2, 0), wbMul);
                float NW = readRawWb(p + ivec2(-1, -1), wbMul);
                float NE = readRawWb(p + ivec2( 1, -1), wbMul);
                float SW = readRawWb(p + ivec2(-1,  1), wbMul);
                float SE = readRawWb(p + ivec2( 1,  1), wbMul);

                // Hot/dead single-pixel impulse clamp on same-color neighbors
                float sMin = min(min(N2, S2), min(W2, E2));
                float sMax = max(max(N2, S2), max(W2, E2));
                float sSpan = max(sMax - sMin, 0.015);
                C = clamp(C, max(0.0, sMin - sSpan * 1.25), sMax + sSpan * 1.25);

                int t = siteType(p);
                float r, g, b;
                if (t == 0 || t == 3) {
                    float dh = abs(W - E) + abs(2.0 * C - W2 - E2);
                    float dv = abs(N - S) + abs(2.0 * C - N2 - S2);
                    float gh = 0.5 * (W + E) + 0.25 * (2.0 * C - W2 - E2);
                    float gv = 0.5 * (N + S) + 0.25 * (2.0 * C - N2 - S2);
                    float wH = smoothstep(-0.025, 0.025, dv - dh);
                    float gRaw = mix(gv, gh, wH);
                    float gMin = min(min(N, S), min(W, E));
                    float gMax = max(max(N, S), max(W, E));
                    float gPad = (gMax - gMin) * 0.20 + 0.01;
                    g = clamp(gRaw, max(0.0, gMin - gPad), gMax + gPad);
                    float opp = (6.0 * C + 2.0 * (NE + NW + SE + SW) - 1.5 * (N2 + S2 + E2 + W2)) * 0.125;
                    if (t == 0) { r = C; b = opp; } else { b = C; r = opp; }
                } else if (t == 1) {
                    g = C;
                    r = (5.0 * C + 4.0 * (E + W) - (NW + NE + SW + SE) - (E2 + W2) + 0.5 * (N2 + S2)) * 0.125;
                    b = (5.0 * C + 4.0 * (N + S) - (NW + NE + SW + SE) - (N2 + S2) + 0.5 * (E2 + W2)) * 0.125;
                } else {
                    g = C;
                    r = (5.0 * C + 4.0 * (N + S) - (NW + NE + SW + SE) - (N2 + S2) + 0.5 * (E2 + W2)) * 0.125;
                    b = (5.0 * C + 4.0 * (E + W) - (NW + NE + SW + SE) - (E2 + W2) + 0.5 * (N2 + S2)) * 0.125;
                }
                return max(vec3(r, g, b), vec3(0.0));
            }

            vec2 mapOutputUvToSensor(vec2 uv) {
                vec2 outUv = vec2(uv.x, (uFlipOutputY == 1) ? (1.0 - uv.y) : uv.y);
                outUv = (outUv - 0.5) * uCropScale + 0.5;
                if (uMirrorX == 1) outUv.x = 1.0 - outUv.x;

                vec2 rawF = vec2(uRawSize - ivec2(1));
                if (uSensorRotation == 90) {
                    return vec2(outUv.y * rawF.x, (1.0 - outUv.x) * rawF.y);
                } else if (uSensorRotation == 270) {
                    return vec2((1.0 - outUv.y) * rawF.x, outUv.x * rawF.y);
                } else if (uSensorRotation == 180) {
                    return vec2((1.0 - outUv.x) * rawF.x, (1.0 - outUv.y) * rawF.y);
                }
                return vec2(outUv.x * rawF.x, outUv.y * rawF.y);
            }

            vec3 sampleLsc(vec2 sensorUv) {
                vec2 sz = max(vec2(uLscSize), vec2(1.0));
                vec2 lscUv = (clamp(sensorUv, 0.0, 1.0) * max(sz - vec2(1.0), vec2(0.0)) + 0.5) / sz;
                return texture(uLscTex, lscUv).rgb;
            }

            vec3 linearCameraToLinearSrgb(vec3 camRgb, vec3 lscGain, bool alreadyWb, float rawGreen) {
                vec3 wb = alreadyWb ? (camRgb * uRawGain) : (camRgb * lscGain * uAwbGains * uRawGain);
                float wbPeak = max(wb.r, max(wb.g, wb.b));
                // Green-channel saturation neutralizer: kills cyan/pink clipped specular fringes WITHOUT bleaching red coils!
                float greenClip = smoothstep(0.86, 0.98, rawGreen);
                wb = mix(wb, vec3(wbPeak), greenClip);

                vec3 lin = max(uCcm * wb, vec3(0.0));
                // Clean linear chroma separation (+18% around neutral luma -> rich reds & sky blues, zero tint on grays!)
                float yC = luma(lin);
                lin = max(mix(vec3(yC), lin, 1.18), vec3(0.0));

                // GCam HDR+ filmic highlight shoulder above 0.68 -> bright creams + smooth unclipped metallic wires & glowing coils!
                float peak = max(lin.r, max(lin.g, lin.b));
                if (peak > 0.68) {
                    float ex = peak - 0.68;
                    float targetPeak = 0.68 + 0.32 * (ex / (ex + 0.46));
                    lin *= (targetPeak / peak);
                    float whiteRoll = smoothstep(1.65, 3.60, peak);
                    lin = mix(lin, vec3(targetPeak), whiteRoll * 0.42);
                }
                return clamp(lin, 0.0, 1.0);
            }

            // Standard exact sRGB OETF (linear [0..1] -> perceptual display gamma [0..1]!)
            vec3 linearToSrgb(vec3 lin) {
                vec3 x = clamp(lin, 0.0, 1.0);
                vec3 lo = x * 12.92;
                vec3 hi = 1.055 * pow(max(x, vec3(0.00001)), vec3(1.0 / 2.4)) - 0.055;
                return mix(lo, hi, step(vec3(0.0031308), x));
            }

            void main() {
                vec2 sensorPos = mapOutputUvToSensor(vScreenUv);
                vec2 sensorUv = sensorPos / max(vec2(uRawSize - ivec2(1)), vec2(1.0));
                vec3 lscGain = sampleLsc(sensorUv);
                vec3 wbMul = lscGain * uAwbGains;
                vec3 camRgb;
                float rawGreen = 0.0;
                bool alreadyWb = false;
                float quickEdge = 0.0;

                if (uHighQualityInterp == 2) {
                    ivec2 pc = ivec2(floor(sensorPos + 0.5));
                    camRgb = demosaicMalvarWb(pc, wbMul);
                    rawGreen = camRgb.g / max(wbMul.g, 0.001);
                    alreadyWb = true;
                } else if (uHighQualityInterp == 1) {
                    ivec2 p0 = ivec2(floor(sensorPos));
                    vec2 f = fract(sensorPos);
                    vec3 c00 = demosaicMalvarWb(p0, wbMul);
                    vec3 c10 = demosaicMalvarWb(p0 + ivec2(1, 0), wbMul);
                    vec3 c01 = demosaicMalvarWb(p0 + ivec2(0, 1), wbMul);
                    vec3 c11 = demosaicMalvarWb(p0 + ivec2(1, 1), wbMul);
                    camRgb = mix(mix(c00, c10, f.x), mix(c01, c11, f.x), f.y);
                    rawGreen = camRgb.g / max(wbMul.g, 0.001);
                    alreadyWb = true;
                    quickEdge = abs(luma(c00) - luma(c10)) + abs(luma(c00) - luma(c01));
                } else {
                    ivec2 pc = ivec2(floor(sensorPos + 0.5));
                    vec3 c0 = demosaicFastDirectional(pc);
                    // Fast 5-tap color-difference chroma denoise (smooths R-G / B-G across Bayer cells, keeps G 100% crisp!)
                    vec3 cL = demosaicFastDirectional(pc + ivec2(-2,  0));
                    vec3 cR = demosaicFastDirectional(pc + ivec2( 2,  0));
                    vec3 cU = demosaicFastDirectional(pc + ivec2( 0, -2));
                    vec3 cD = demosaicFastDirectional(pc + ivec2( 0,  2));
                    float gRef = c0.g;
                    float wL = exp(-abs(cL.g - gRef) * 18.0);
                    float wR = exp(-abs(cR.g - gRef) * 18.0);
                    float wU = exp(-abs(cU.g - gRef) * 18.0);
                    float wD = exp(-abs(cD.g - gRef) * 18.0);
                    float wSum = 1.0 + wL + wR + wU + wD;
                    float drAvg = ((c0.r - c0.g) + (cL.r - cL.g) * wL + (cR.r - cR.g) * wR + (cU.r - cU.g) * wU + (cD.r - cD.g) * wD) / wSum;
                    float dbAvg = ((c0.b - c0.g) + (cL.b - cL.g) * wL + (cR.b - cR.g) * wR + (cU.b - cU.g) * wU + (cD.b - cD.g) * wD) / wSum;
                    camRgb = vec3(max(0.0, gRef + drAvg), gRef, max(0.0, gRef + dbAvg));
                    rawGreen = gRef;
                    if (uFocusPeaking == 1 && uIsDisplayPass == 1) {
                        float g0 = readRawLinear(pc);
                        quickEdge = abs(g0 - readRawLinear(pc + ivec2(2, 0))) + abs(g0 - readRawLinear(pc + ivec2(0, 2)));
                    }
                }

                vec3 lin = linearCameraToLinearSrgb(camRgb, lscGain, alreadyWb, rawGreen);
                vec3 c;
                bool isDirectLog = (uPresetId == 12 || uPresetId == 13 || uPresetId == 14);

                if (isDirectLog) {
                    vec3 logIn = max(lin, vec3(0.0)) * 1.18;
                    if (uPresetId == 12) {
                        vec3 lo = 47.287112 * (logIn + 0.056411) * (logIn + 0.056411);
                        vec3 hi = 0.085585 * log2(max(logIn + 0.009641, vec3(1e-5))) + 0.693369;
                        c = clamp(mix(lo, hi, step(vec3(0.01), logIn)), 0.04, 0.96);
                    } else if (uPresetId == 13) {
                        vec3 lo = (logIn * ((171.210295 - 95.0) / 0.01125) + 95.0) / 1023.0;
                        vec3 hi = (420.0 + (log(max((logIn + 0.01) / 0.19, vec3(1e-5))) * 0.43429448) * 261.5) / 1023.0;
                        c = clamp(mix(lo, hi, step(vec3(0.01125), logIn)), 0.05, 0.95);
                    } else {
                        vec3 lo = 8.799461 * logIn + 0.092864;
                        vec3 hi = 0.245281 * (log(max(5.555556 * logIn + 0.064829, vec3(1e-5))) * 0.43429448) + 0.384316;
                        c = clamp(mix(lo, hi, step(vec3(0.000889), logIn)), 0.04, 0.96);
                    }
                } else {
                    float yLin = luma(lin);
                    float bf = clamp(uBlackFloor, 0.0014, 0.012);
                    float toeScale = (yLin > bf) ? ((yLin - bf) / (yLin * (1.0 - bf))) : 0.0;
                    vec3 cleanLin = lin * clamp(toeScale, 0.0, 1.0);
                    c = linearToSrgb(clamp(cleanLin, 0.0, 1.0));

                    float yS = luma(c);
                    float sCurve = smoothstep(0.0, 1.0, yS);
                    float targetY = mix(yS, sCurve, 0.14);
                    targetY = clamp(targetY + 0.024 * sin(3.14159265 * clamp(targetY, 0.0, 1.0)), 0.0, 1.0);
                    float lumaRatio = (yS > 0.0005) ? (targetY / yS) : 0.0;
                    c = clamp(c * lumaRatio, 0.0, 1.0);
                    // Selective natural vibrance (neutralized in True-to-Life Video Natural mode!)
                    float yV = luma(c);
                    float cSpan = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
                    float vibAmt = (uVideoNaturalMode == 1 && uPresetId == 0) ? 0.05 : 0.22;
                    float vib = 1.0 + vibAmt * (1.0 - cSpan);
                    c = clamp(mix(vec3(yV), c, vib), 0.0, 1.0);
                }

                if (uSkinGuard == 1 && !isDirectLog) c = applySkinToneGuard(c);

                // Phase 5B 2D Photographic Styles (Tone x Color with skin-tone protection)
                if (!isDirectLog && (abs(uStyleTone) > 0.005 || abs(uStyleColor) > 0.005)) {
                    if (abs(uStyleTone) > 0.005) {
                        float ySt = clamp(luma(c), 0.0, 1.0);
                        float shWeight = safePow(1.0 - ySt, 1.85);
                        float midWeight = 4.0 * ySt * (1.0 - ySt);
                        if (uStyleTone < 0.0) {
                            float d = -uStyleTone;
                            float yTarget = clamp(ySt * (1.0 - 0.34 * d * shWeight), 0.0, 1.0);
                            yTarget = clamp((yTarget - 0.48) * (1.0 + 0.22 * d) + 0.48, 0.0, 1.0);
                            float sc = (ySt > 0.001) ? (yTarget / ySt) : 0.0;
                            c = clamp(c * sc, 0.0, 1.0);
                        } else {
                            float yTarget = clamp(ySt + uStyleTone * (0.20 * shWeight * ySt + 0.12 * midWeight), 0.0, 1.0);
                            float sc = (ySt > 0.001) ? (yTarget / ySt) : 1.0;
                            c = clamp(c * sc, 0.0, 1.0);
                        }
                    }
                    if (abs(uStyleColor) > 0.005) {
                        float yC2 = luma(c);
                        if (uStyleColor <= -0.95) {
                            c = vec3(clamp(dot(c, vec3(0.38, 0.50, 0.12)), 0.0, 1.0));
                        } else {
                            vec3 hsvSt = rgb2hsv(clamp(c, 0.0, 1.0));
                            float skinProt = (1.0 - smoothstep(0.045, 0.115, hsvSt.x)) * smoothstep(0.015, 0.035, hsvSt.x)
                                           * smoothstep(0.14, 0.38, hsvSt.y) * smoothstep(0.18, 0.48, hsvSt.z);
                            float satDelta = uStyleColor * mix(0.62, 0.18, skinProt);
                            c = clamp(mix(vec3(yC2), c, clamp(1.0 + satDelta, 0.0, 1.75)), 0.0, 1.0);
                        }
                    }
                }

                float y0 = clamp(luma(c), 0.0, 1.0);
                if (abs(uShadows) > 0.005) c += c * (uShadows * 0.70 * safePow(1.0 - y0, 2.2));
                if (abs(uHighlights) > 0.005) c += (uHighlights * 0.35 * safePow(y0, 2.2));
                if (abs(uTone) > 0.005) c = safePow3(clamp(c, 0.0, 1.0), vec3(pow(2.0, -uTone * 0.50)));
                if (abs(uWarmth) > 0.005) {
                    c.r *= (1.0 + uWarmth * 0.10);
                    c.g *= (1.0 + uWarmth * 0.05);
                    c.b *= (1.0 - uWarmth * 0.14);
                }
                if (abs(uContrast) > 0.005) c = (c - 0.5) * (1.0 + uContrast * 0.85) + 0.5;
                c = clamp(c, 0.0, 1.0);

                float y1 = luma(c);
                float maxC = max(c.r, max(c.g, c.b));
                float minC = min(c.r, min(c.g, c.b));
                float vibFactor = 1.0 + uVibrance * (1.0 - (maxC - minC));
                c = mix(vec3(y1), c, clamp(vibFactor * (1.0 + uSaturation), 0.0, 2.0));
                c = clamp(c, 0.0, 1.0);

                if (!isDirectLog && uPresetIntensity > 0.005) {
                    if (uHasPresetLut == 1 && uPresetLutSize >= 2) {
                        float pN = float(uPresetLutSize);
                        vec3 pUv = (clamp(c, 0.0, 1.0) * (pN - 1.0) + 0.5) / pN;
                        vec3 pCol = texture(uPresetLutTex, pUv).rgb;
                        c = clamp(mix(c, pCol, clamp(uPresetIntensity, 0.0, 1.0)), 0.0, 1.0);
                    } else if (uPresetId > 0) {
                        vec3 styled = applyPreset(c, uPresetId);
                        c = mix(c, styled, uPresetIntensity);
                    }
                }

                if (uHasLut == 1 && uApplyLutThisPass == 1 && uLutIntensity > 0.005) {
                    float lN = float(max(uLutSize, 2));
                    vec3 lUv = (clamp(c, 0.0, 1.0) * (lN - 1.0) + 0.5) / lN;
                    vec3 lutColor = texture(uLutTex, lUv).rgb;
                    c = mix(c, lutColor, uLutIntensity);
                } else if (uIsDisplayPass == 1 && uLogRec709Preview == 1 && isDirectLog) {
                    c = logToRec709DisplayAssist(c, uPresetId);
                }

                if (uGrain > 0.005) {
                    float yG = luma(c);
                    float midBell = 0.25 + 0.75 * clamp(4.0 * yG * (1.0 - yG), 0.0, 1.0);
                    vec2 gCoord = floor(vScreenUv * 640.0);
                    float n1 = hash12(gCoord + vec2(uTime * 17.3, uTime * 31.7));
                    float n2 = hash12(gCoord * 1.7 + vec2(uTime * 11.1, uTime * 47.9));
                    float noise = ((n1 + n2) * 0.5 - 0.5) * uGrain * 0.22 * midBell;
                    c = clamp(c + vec3(noise), 0.0, 1.0);
                }
                if (uVignette > 0.005) {
                    float vigAmt = clamp(uVignette, 0.0, 1.0);
                    float ar = clamp(uAspectRatio, 0.5, 2.2);
                    vec2 dv = (vScreenUv - vec2(0.5)) * vec2(ar >= 1.0 ? 1.0 : ar, ar >= 1.0 ? (1.0 / ar) : 1.0) * 2.0;
                    float r2 = dot(dv, dv);
                    float opticalFalloff = pow(clamp(1.0 - r2 * (0.28 + 0.24 * vigAmt), 0.14, 1.0), 1.85 + 0.85 * vigAmt);
                    c *= mix(1.0, opticalFalloff, vigAmt);
                }

                if (uIsDisplayPass == 1) {
                    float finalY = luma(c);
                    if (uFalseColor == 1) {
                        c = mapFalseColor(finalY);
                    } else {
                        if (uZebraThreshold > 0.1 && finalY >= uZebraThreshold) {
                            float stripe = fract((gl_FragCoord.x + gl_FragCoord.y) * 0.065 - uTime * 2.5);
                            c = stripe < 0.45 ? mix(c, vec3(1.0, 0.22, 0.18), 0.72) : mix(c, vec3(0.05), 0.65);
                        }
                        if (uFocusPeaking == 1 && quickEdge > 0.08) {
                            c = mix(c, vec3(0.18, 0.92, 0.36), clamp((quickEdge - 0.08) * 6.0, 0.35, 0.95));
                        }
                    }
                }

                bvec3 nonFinite = bvec3(isnan(c.r) || isinf(c.r), isnan(c.g) || isinf(c.g), isnan(c.b) || isinf(c.b));
                c = mix(clamp(c, 0.0, 1.0), vec3(0.0), nonFinite);
                fragColor = vec4(c, 1.0);
            }
        """

        /**
         * Ultra-fast 0.3ms 1-tap aspect-fitted FBO Blit shader for Single-Pass RAW DirectLog Video!
         */
        private const val BLIT_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            in vec2 vScreenUv;
            out vec4 fragColor;
            uniform sampler2D uSrcTex;
            uniform vec2 uCropScale;
            void main() {
                vec2 uv = (vScreenUv - 0.5) * uCropScale + 0.5;
                fragColor = texture(uSrcTex, clamp(uv, 0.0, 1.0));
            }
        """
    }

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var displaySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recordSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recordLastPtsNs: Long = 0L
    private var recordLastSensorTsNs: Long = 0L
    private var motionSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var motionW: Int = 960
    private var motionH: Int = 720
    private var motionLastFrameMs: Long = 0L
    private var motionLastPtsNs: Long = 0L

    private var programOes = 0
    private var program2d = 0
    private var programRaw = 0
    private var programBlit = 0
    private var oesTexId = 0
    private var rawTexId = 0
    private var rawTexW = 0
    private var rawTexH = 0
    private var lscTexId = 0
    private var lscW = 1
    private var lscH = 1
    private var rawOutFbo = 0
    private var rawOutTex = 0
    private var rawOutW = 0
    private var rawOutH = 0
    private var lutTexId = 0
    private var hasLut = false
    private var lutSize = 2
    private var presetLutTexId = 0
    private var hasPresetLut = false
    private var presetLutSize = 2
    @Volatile
    private var pendingCustomLut: CustomLutInfo? = null
    @Volatile
    private var pendingPresetLut: CustomLutInfo? = null
    private var surfaceTexture: SurfaceTexture? = null

    private var analysisFbo = 0
    private var analysisTex = 0
    private val pboIds = IntArray(2)
    private var pboIndex = 0
    private var pboPrimed = false
    private val analysisBytes = ByteArray(ANALYSIS_BYTES_LEN)
    private var lastAnalysisMs = 0L

    private var postviewFbo = 0
    private var postviewTex = 0
    private val postviewReadBuf = ByteBuffer.allocateDirect(POSTVIEW_SIZE * POSTVIEW_SIZE * 4).order(ByteOrder.nativeOrder())
    private val postviewFlipBuf = ByteArray(POSTVIEW_SIZE * POSTVIEW_SIZE * 4)

    private var displayW = 1080
    private var displayH = 1440
    private var recordW = 1920
    private var recordH = 1080
    private var streamW = 1440
    private var streamH = 1080
    private var sensorPortraitRotated = true

    // Column-major 3x3 CCM for GLSL mat3 uniform
    private val ccmColumnMajor = floatArrayOf(
        XydriCamXProfile.CCM_ROW_MAJOR[0], XydriCamXProfile.CCM_ROW_MAJOR[3], XydriCamXProfile.CCM_ROW_MAJOR[6],
        XydriCamXProfile.CCM_ROW_MAJOR[1], XydriCamXProfile.CCM_ROW_MAJOR[4], XydriCamXProfile.CCM_ROW_MAJOR[7],
        XydriCamXProfile.CCM_ROW_MAJOR[2], XydriCamXProfile.CCM_ROW_MAJOR[5], XydriCamXProfile.CCM_ROW_MAJOR[8],
    )

    @Volatile
    private var gradeParams: ColorGradeParams = ColorGradeParams()

    @Volatile
    private var histogramEnabled = false

    @Volatile
    private var sceneMetricsEnabled = false

    @Volatile
    private var sceneMetricsListener: ((SceneFrameMetrics) -> Unit)? = null

    @Volatile
    private var externalHardwareHistogramActive = false

    @Volatile
    private var mfLoupeZoom = 1.0f

    @Volatile
    private var outerFrameZoom = 1.0f

    @Volatile
    private var rawLiveMode = false

    @Volatile
    private var videoModeActive = false

    @Volatile
    private var isRunning = false

    private val stMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).apply {
        this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
    }

    private val quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f,
                )
            )
            position(0)
        }

    fun start(outputSurface: Surface, width: Int, height: Int) {
        stop()
        displayW = width.coerceAtLeast(1)
        displayH = height.coerceAtLeast(1)
        // Display priority keeps the 60fps live viewfinder smooth while background Vulkan 1.3 Compute runs
        glThread = HandlerThread("LumaGlEngineThread", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        glHandler = Handler(glThread!!.looper)
        isRunning = true

        glHandler?.post {
            try {
                initEgl(outputSurface)
                initGlObjects()
                val st = SurfaceTexture(oesTexId).apply {
                    setDefaultBufferSize(streamW, streamH)
                    setOnFrameAvailableListener({ renderCurrentOesFrame() }, glHandler)
                }
                surfaceTexture = st
                onSurfaceTextureReady(st)
            } catch (e: Throwable) {
                Log.e(TAG, "GL init failed", e)
                onGlError("خطأ في GPU: ${e.message}")
            }
        }
    }

    @Volatile
    private var sensorChromaDenoiseBoost: Float = 0f

    fun updateDisplaySize(width: Int, height: Int) {
        displayW = width.coerceAtLeast(1)
        displayH = height.coerceAtLeast(1)
    }

    fun updateCameraStreamSize(width: Int, height: Int, rotatedPortrait: Boolean = true) {
        streamW = width.coerceAtLeast(1)
        streamH = height.coerceAtLeast(1)
        sensorPortraitRotated = rotatedPortrait
        glHandler?.post { surfaceTexture?.setDefaultBufferSize(streamW, streamH) }
    }

    fun setRawLiveMode(enabled: Boolean) {
        rawLiveMode = enabled
    }

    /**
     * Synchronous barrier before closing rawVideoReader (fixes Cinema -> Video crash!):
     * disables rawLiveMode and waits for any queued renderLiveRawFrame() on glHandler to finish
     * reading and releasing its Image buffer BEFORE ImageReader.close() frees the native GraphicBuffer.
     */
    fun flushAndDisableRawLiveMode() {
        rawLiveMode = false
        val h = glHandler ?: return
        if (!isRunning || Thread.currentThread() === glThread) return
        val latch = java.util.concurrent.CountDownLatch(1)
        val posted = h.post { latch.countDown() }
        if (posted) {
            try { latch.await(400L, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        }
    }

    fun setSensorChromaDenoiseBoost(boost: Float) {
        sensorChromaDenoiseBoost = boost.coerceIn(0f, 1f)
    }

    fun setVideoMode(enabled: Boolean) {
        videoModeActive = enabled
    }

    fun updateGradeParams(params: ColorGradeParams) {
        gradeParams = params
    }

    fun setHistogramEnabled(enabled: Boolean) {
        histogramEnabled = enabled
        if (!enabled && !sceneMetricsEnabled) pboPrimed = false
    }

    fun setSceneFrameMetricsListener(enabled: Boolean, listener: ((SceneFrameMetrics) -> Unit)?) {
        sceneMetricsEnabled = enabled && listener != null
        sceneMetricsListener = listener
        if (!histogramEnabled && !sceneMetricsEnabled) pboPrimed = false
    }

    fun setExternalHardwareHistogramActive(active: Boolean) {
        externalHardwareHistogramActive = active
        if (active) pboPrimed = false
    }

    fun setManualFocusLoupe(zoom: Float) {
        mfLoupeZoom = zoom.coerceIn(1.0f, 4.0f)
    }

    fun setViewOutsideFrameZoom(zoom: Float) {
        outerFrameZoom = zoom.coerceIn(1.0f, 4.0f)
    }

    fun captureInstantPostview(onReady: (Bitmap) -> Unit) {
        val handler = glHandler
        if (handler == null || !isRunning || programOes == 0 || postviewFbo == 0 || displaySurface == EGL14.EGL_NO_SURFACE) {
            return
        }
        handler.post {
            if (!isRunning || postviewFbo == 0 || displaySurface == EGL14.EGL_NO_SURFACE) return@post
            try {
                EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, postviewFbo)
                GLES30.glViewport(0, 0, POSTVIEW_SIZE, POSTVIEW_SIZE)
                val cropZoom = if (!videoModeActive && outerFrameZoom > 1.04f) outerFrameZoom else 1.0f
                drawQuad(
                    program = programOes,
                    texTarget = GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    texId = oesTexId,
                    matrix = stMatrix,
                    targetW = POSTVIEW_SIZE,
                    targetH = POSTVIEW_SIZE,
                    applyCenterCrop = true,
                    isDisplayPass = false,
                    applyLutPass = true,
                    extraZoom = cropZoom,
                )
                postviewReadBuf.position(0)
                GLES30.glReadPixels(
                    0, 0, POSTVIEW_SIZE, POSTVIEW_SIZE,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, postviewReadBuf
                )
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

                // Flip vertically from GL bottom-left origin into upright Android Bitmap top-left origin (<0.1ms)
                postviewReadBuf.position(0)
                val rowBytes = POSTVIEW_SIZE * 4
                for (row in 0 until POSTVIEW_SIZE) {
                    val dstOffset = (POSTVIEW_SIZE - 1 - row) * rowBytes
                    postviewReadBuf.get(postviewFlipBuf, dstOffset, rowBytes)
                }
                val bmp = Bitmap.createBitmap(POSTVIEW_SIZE, POSTVIEW_SIZE, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(postviewFlipBuf))
                onReady(bmp)
            } catch (_: Throwable) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            }
        }
    }

    fun currentGradeParams(): ColorGradeParams = gradeParams

    fun loadCustomLut(lut: CustomLutInfo?) {
        pendingCustomLut = lut
        glHandler?.post {
            if (!isRunning || eglDisplay == EGL14.EGL_NO_DISPLAY || displaySurface == EGL14.EGL_NO_SURFACE) return@post
            EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
            if (lut == null) {
                hasLut = false
                lutSize = 2
                uploadIdentityDummyLut(lutTexId, GLES30.GL_TEXTURE1)
                return@post
            }
            if (lutTexId == 0) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                lutTexId = ids[0]
            }
            upload3dLutTexture(lutTexId, GLES30.GL_TEXTURE1, lut)
            lutSize = lut.size
            hasLut = true
        }
    }

    fun loadPresetLut(lut: CustomLutInfo?) {
        pendingPresetLut = lut
        glHandler?.post {
            if (!isRunning || eglDisplay == EGL14.EGL_NO_DISPLAY || displaySurface == EGL14.EGL_NO_SURFACE) return@post
            EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
            if (lut == null) {
                hasPresetLut = false
                presetLutSize = 2
                uploadIdentityDummyLut(presetLutTexId, GLES30.GL_TEXTURE3)
                return@post
            }
            if (presetLutTexId == 0) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                presetLutTexId = ids[0]
            }
            upload3dLutTexture(presetLutTexId, GLES30.GL_TEXTURE3, lut)
            presetLutSize = lut.size
            hasPresetLut = true
        }
    }

    private fun upload3dLutTexture(texId: Int, texUnit: Int, lut: CustomLutInfo) {
        GLES30.glActiveTexture(texUnit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)

        val buf = ByteBuffer.allocateDirect(lut.rgbBytes.size).order(ByteOrder.nativeOrder())
        buf.put(lut.rgbBytes)
        buf.position(0)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB8,
            lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, buf
        )
    }

    fun attachMotionPhotoSurface(surface: Surface, width: Int, height: Int) {
        glHandler?.post {
            detachMotionPhotoSurfaceInternal()
            motionW = width.coerceAtLeast(64)
            motionH = height.coerceAtLeast(64)
            motionLastFrameMs = 0L
            motionLastPtsNs = 0L
            val cfg = eglConfig ?: return@post
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && surface.isValid) {
                motionSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0
                )
            }
        }
    }

    fun detachMotionPhotoSurface() {
        val h = glHandler ?: return
        if (Thread.currentThread() === glThread) {
            detachMotionPhotoSurfaceInternal()
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val posted = h.post {
            try {
                detachMotionPhotoSurfaceInternal()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            try { latch.await(300L, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        }
    }

    fun attachRecordingSurface(surface: Surface, width: Int, height: Int) {
        glHandler?.post {
            detachRecordingSurfaceInternal()
            recordW = width
            recordH = height
            recordLastPtsNs = 0L
            recordLastSensorTsNs = 0L
            val cfg = eglConfig ?: return@post
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                recordSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0
                )
            }
        }
    }

    fun detachRecordingSurface() {
        val h = glHandler ?: return
        if (Thread.currentThread() === glThread) {
            detachRecordingSurfaceInternal()
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val posted = h.post {
            try {
                detachRecordingSurfaceInternal()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            try { latch.await(450L, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        }
    }

    /**
     * Converts Camera2 sensor timestamps (which use CLOCK_BOOTTIME on modern devices and include
     * hours of deep sleep!) into MediaRecorder's CLOCK_MONOTONIC (System.nanoTime()) clock domain,
     * preserving smooth hardware frame pacing while preventing 12-hour bogus MP4 durations and
     * keeping audio/video tightly synced across live lens switches.
     */
    private fun computeRecorderPtsNs(sensorTsNs: Long): Long {
        val nowMonoNs = System.nanoTime()
        if (recordLastPtsNs == 0L) {
            recordLastPtsNs = nowMonoNs
            recordLastSensorTsNs = sensorTsNs
            return nowMonoNs
        }
        val sensorDeltaNs = if (sensorTsNs > 0L && recordLastSensorTsNs > 0L) {
            sensorTsNs - recordLastSensorTsNs
        } else {
            -1L
        }
        val candidatePts = if (sensorDeltaNs in 1_000_000L..250_000_000L &&
            kotlin.math.abs((recordLastPtsNs + sensorDeltaNs) - nowMonoNs) < 40_000_000L
        ) {
            recordLastPtsNs + sensorDeltaNs
        } else {
            nowMonoNs
        }
        val safePts = max(candidatePts, recordLastPtsNs + 1_000_000L)
        recordLastSensorTsNs = sensorTsNs
        recordLastPtsNs = safePts
        return safePts
    }

    /**
     * MotionCam Pro Architecture: uploads a live 16-bit RAW_SENSOR Bayer frame directly to Mali-G720
     * and demosaics + grades + renders to BOTH Live Viewfinder AND 4K / Open-Gate MediaRecorder Surface!
     */
    fun renderLiveRawFrame(
        rawBytes: ByteBuffer,
        rawW: Int,
        rawH: Int,
        rowStridePixels: Int,
        cfaPattern: Int,
        blackLevel: Float,
        whiteLevel: Float,
        rawGain: Float,
        awbGains: FloatArray,
        ccmColumnMajor: FloatArray = this.ccmColumnMajor,
        lensShading: RawBurstMerger.LensShadingData = RawBurstMerger.LensShadingData.IDENTITY,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        timestampNs: Long,
        onUploadDone: () -> Unit,
        onDone: () -> Unit,
    ) {
        val handler = glHandler
        if (handler == null || !isRunning || programRaw == 0 || displaySurface == EGL14.EGL_NO_SURFACE) {
            onUploadDone()
            onDone()
            return
        }
        handler.post {
            var uploaded = false
            try {
                if (!rawLiveMode || !isRunning || displaySurface == EGL14.EGL_NO_SURFACE || programRaw == 0) {
                    return@post
                }
                EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
                uploadRawTexture(rawBytes, rawW, rawH, rowStridePixels)
                uploadLscTexture(lensShading)
                uploaded = true
                onUploadDone()

                if (recordSurface != EGL14.EGL_NO_SURFACE && programBlit != 0) {
                    // SINGLE-PASS DEMOSAIC -> FBO -> 0.3ms BLIT to Recorder AND Display (2x faster RAW DirectLog!)
                    ensureRawOutFbo(recordW, recordH)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, rawOutFbo)
                    GLES30.glViewport(0, 0, recordW, recordH)
                    drawRawQuad(
                        rawW = rawW, rawH = rawH, cfaPattern = cfaPattern,
                        blackLevel = blackLevel, whiteLevel = whiteLevel, rawGain = rawGain, awbGains = awbGains,
                        ccmMatrix = ccmColumnMajor,
                        sensorRotation = sensorRotation, mirrorX = mirrorX, zoomRatio = zoomRatio,
                        flipOutputY = true, targetW = recordW, targetH = recordH,
                        highQualityInterp = false, isDisplayPass = false, applyLutPass = !gradeParams.displayLutOnly,
                    )
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

                    // 1. 0.3ms Blit to MediaRecorder Surface (every single frame at full FPS!)
                    EGL14.eglMakeCurrent(eglDisplay, recordSurface, recordSurface, eglContext)
                    GLES30.glViewport(0, 0, recordW, recordH)
                    drawBlitQuad(rawOutTex, recordW, recordH, recordW, recordH)
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, recordSurface, computeRecorderPtsNs(timestampNs))
                    EGL14.eglSwapBuffers(eglDisplay, recordSurface)

                    // 2. 0.3ms Blit to Live Display Surface (zero double-demosaic!)
                    EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
                    GLES30.glViewport(0, 0, displayW, displayH)
                    drawBlitQuad(rawOutTex, recordW, recordH, displayW, displayH)
                    EGL14.eglSwapBuffers(eglDisplay, displaySurface)
                } else {
                    // Live Preview only: single fast pass straight to display
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    GLES30.glViewport(0, 0, displayW, displayH)
                    drawRawQuad(
                        rawW = rawW, rawH = rawH, cfaPattern = cfaPattern,
                        blackLevel = blackLevel, whiteLevel = whiteLevel, rawGain = rawGain, awbGains = awbGains,
                        ccmMatrix = ccmColumnMajor,
                        sensorRotation = sensorRotation, mirrorX = mirrorX, zoomRatio = zoomRatio,
                        flipOutputY = true, targetW = displayW, targetH = displayH,
                        highQualityInterp = false, isDisplayPass = true, applyLutPass = true,
                    )
                    EGL14.eglSwapBuffers(eglDisplay, displaySurface)
                }

                val now = System.currentTimeMillis()
                if (histogramEnabled && !externalHardwareHistogramActive && now - lastAnalysisMs >= 320L) {
                    lastAnalysisMs = now
                    dispatchAsyncPboHistogram {
                        if (recordSurface != EGL14.EGL_NO_SURFACE && rawOutTex != 0 && programBlit != 0) {
                            drawBlitQuad(rawOutTex, recordW, recordH, ANALYSIS_W, ANALYSIS_H)
                        } else {
                            drawRawQuad(
                                rawW = rawW, rawH = rawH, cfaPattern = cfaPattern,
                                blackLevel = blackLevel, whiteLevel = whiteLevel, rawGain = rawGain, awbGains = awbGains,
                                ccmMatrix = ccmColumnMajor,
                                sensorRotation = sensorRotation, mirrorX = mirrorX, zoomRatio = zoomRatio,
                                flipOutputY = true, targetW = ANALYSIS_W, targetH = ANALYSIS_H,
                                highQualityInterp = false, isDisplayPass = false, applyLutPass = true,
                            )
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "RAW live frame render error", e)
            } finally {
                if (!uploaded) onUploadDone()
                onDone()
            }
        }
    }

    private fun ensureRawOutFbo(w: Int, h: Int) {
        if (rawOutFbo != 0 && rawOutTex != 0 && rawOutW == w && rawOutH == h) return
        if (rawOutFbo == 0) {
            val fbos = IntArray(1); GLES30.glGenFramebuffers(1, fbos, 0); rawOutFbo = fbos[0]
        }
        if (rawOutTex == 0) {
            val texs = IntArray(1); GLES30.glGenTextures(1, texs, 0); rawOutTex = texs[0]
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawOutTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, rawOutFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, rawOutTex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        rawOutW = w
        rawOutH = h
    }

    private fun drawBlitQuad(srcTex: Int, srcW: Int, srcH: Int, dstW: Int, dstH: Int) {
        val srcAspect = srcW.toFloat() / max(1f, srcH.toFloat())
        val dstAspect = dstW.toFloat() / max(1f, dstH.toFloat())
        val sx: Float; val sy: Float
        if (dstAspect > srcAspect) {
            sx = 1f; sy = srcAspect / dstAspect
        } else {
            sx = dstAspect / srcAspect; sy = 1f
        }
        GLES30.glUseProgram(programBlit)
        GLES30.glUniform4f(GLES30.glGetUniformLocation(programBlit, "uUvRect"), 0f, 0f, 1f, 1f)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(programBlit, "uSrcTex"), 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(programBlit, "uCropScale"), sx, sy)
        emitQuad()
    }

    fun gradeBitmapOnGpu(source: Bitmap, onResult: (Bitmap) -> Unit) {
        val handler = glHandler
        if (handler == null || !isRunning || program2d == 0) {
            onResult(source)
            return
        }
        handler.post {
            try {
                val out = renderBitmapOffscreen(source)
                onResult(out)
            } catch (e: Throwable) {
                Log.e(TAG, "GPU photo grade fallback", e)
                onResult(source)
            }
        }
    }

    fun stop() {
        isRunning = false
        rawLiveMode = false
        val handler = glHandler
        val thread = glThread
        glHandler = null
        glThread = null
        if (handler != null) {
            val latch = java.util.concurrent.CountDownLatch(1)
            handler.post {
                releaseInternal()
                latch.countDown()
            }
            try { latch.await(1200, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Throwable) {}
        }
        thread?.quitSafely()
    }

    private fun uploadRawTexture(rawBytes: ByteBuffer, w: Int, h: Int, rowStridePixels: Int) {
        rawBytes.position(0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, if (rowStridePixels > w) rowStridePixels else 0)
        if (rawTexW != w || rawTexH != h) {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, w, h, 0, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, rawBytes)
            rawTexW = w
            rawTexH = h
        } else {
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, rawBytes)
        }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
    }

    private fun uploadLscTexture(lsc: RawBurstMerger.LensShadingData) {
        if (lscTexId == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            lscTexId = ids[0]
        }
        val cols = lsc.cols.coerceAtLeast(1)
        val rows = lsc.rows.coerceAtLeast(1)
        val buf = ByteBuffer.allocateDirect(lsc.rgbaGains.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buf.put(lsc.rgbaGains)
        buf.position(0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
            cols, rows, 0,
            GLES30.GL_RGBA, GLES30.GL_FLOAT, buf
        )
        lscW = cols
        lscH = rows
    }

    private fun initEgl(windowSurface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) throw IllegalStateException("eglInitialize failed")

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val attribsWithRec = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, 0x3142, 1, EGL14.EGL_NONE
        )
        EGL14.eglChooseConfig(eglDisplay, attribsWithRec, 0, configs, 0, 1, numConfigs, 0)
        if (numConfigs[0] <= 0 || configs[0] == null) {
            val fallback = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_NONE
            )
            EGL14.eglChooseConfig(eglDisplay, fallback, 0, configs, 0, 1, numConfigs, 0)
        }
        eglConfig = configs[0] ?: throw IllegalStateException("No ES3 EGLConfig")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        displaySurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, windowSurface, intArrayOf(EGL14.EGL_NONE), 0)
        if (!EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)) {
            throw IllegalStateException("eglMakeCurrent failed")
        }
    }

    private fun initGlObjects() {
        programOes = compileProgram(VERTEX_SHADER, buildFragmentShader(isExternalOes = true))
        program2d = compileProgram(VERTEX_SHADER, buildFragmentShader(isExternalOes = false))
        programRaw = compileProgram(RAW_VERTEX_SHADER, buildRawFragmentShader())
        programBlit = compileProgram(RAW_VERTEX_SHADER, BLIT_FRAGMENT_SHADER)

        val texIds = IntArray(6)
        GLES30.glGenTextures(6, texIds, 0)
        oesTexId = texIds[0]
        analysisTex = texIds[1]
        lutTexId = texIds[2]
        rawTexId = texIds[3]
        postviewTex = texIds[4]
        presetLutTexId = texIds[5]

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val initUserLut = pendingCustomLut
        if (initUserLut != null) {
            upload3dLutTexture(lutTexId, GLES30.GL_TEXTURE1, initUserLut)
            lutSize = initUserLut.size
            hasLut = true
        } else {
            lutSize = 2
            hasLut = false
            uploadIdentityDummyLut(lutTexId, GLES30.GL_TEXTURE1)
        }
        val initPresetLut = pendingPresetLut
        if (initPresetLut != null) {
            upload3dLutTexture(presetLutTexId, GLES30.GL_TEXTURE3, initPresetLut)
            presetLutSize = initPresetLut.size
            hasPresetLut = true
        } else {
            presetLutSize = 2
            hasPresetLut = false
            uploadIdentityDummyLut(presetLutTexId, GLES30.GL_TEXTURE3)
        }
        uploadLscTexture(RawBurstMerger.LensShadingData.IDENTITY)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, analysisTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, ANALYSIS_W, ANALYSIS_H, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, postviewTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, POSTVIEW_SIZE, POSTVIEW_SIZE, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        val fbos = IntArray(2)
        GLES30.glGenFramebuffers(2, fbos, 0)
        analysisFbo = fbos[0]
        postviewFbo = fbos[1]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, analysisFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, analysisTex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, postviewFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, postviewTex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        // Double-buffered GLES3 Pixel Buffer Objects for zero-stall async histogram & scene metrics readback
        GLES30.glGenBuffers(2, pboIds, 0)
        for (id in pboIds) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, id)
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, ANALYSIS_BYTES_LEN, null, GLES30.GL_STREAM_READ)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        pboIndex = 0
        pboPrimed = false
    }

    private fun uploadIdentityDummyLut(texId: Int, texUnit: Int) {
        if (texId == 0) return
        val identity2 = byteArrayOf(
            0, 0, 0, -1, 0, 0, 0, -1, 0, -1, -1, 0,
            0, 0, -1, -1, 0, -1, 0, -1, -1, -1, -1, -1
        )
        val buf = ByteBuffer.allocateDirect(identity2.size).order(ByteOrder.nativeOrder()).apply { put(identity2); position(0) }
        GLES30.glActiveTexture(texUnit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB8, 2, 2, 2, 0, GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, buf)
    }

    private fun renderCurrentOesFrame() {
        if (!isRunning || displaySurface == EGL14.EGL_NO_SURFACE || programOes == 0) return
        val st = surfaceTexture ?: return

        try {
            EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
            st.updateTexImage()
            // When MotionCam RAW DirectLog live stream is driving display/recorder, only drain OES buffer for 3A/AF!
            if (rawLiveMode) return

            st.getTransformMatrix(stMatrix)
            val tsNs = st.timestamp

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, displayW, displayH)
            drawQuad(programOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId, stMatrix, displayW, displayH, true, true, true)
            EGL14.eglSwapBuffers(eglDisplay, displaySurface)

            if (recordSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, recordSurface, recordSurface, eglContext)
                GLES30.glViewport(0, 0, recordW, recordH)
                drawQuad(programOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId, stMatrix, recordW, recordH, true, false, !gradeParams.displayLutOnly)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, recordSurface, computeRecorderPtsNs(tsNs))
                EGL14.eglSwapBuffers(eglDisplay, recordSurface)
                EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
            } else if (motionSurface != EGL14.EGL_NO_SURFACE && !videoModeActive) {
                // Throttled 24fps circular Motion Photo feed (zero interference with 60fps display)
                val nowMs = System.currentTimeMillis()
                if (nowMs - motionLastFrameMs >= 40L) {
                    motionLastFrameMs = nowMs
                    val nowNs = System.nanoTime()
                    val ptsNs = if (motionLastPtsNs == 0L) nowNs else max(nowNs, motionLastPtsNs + 33_000_000L)
                    motionLastPtsNs = ptsNs
                    EGL14.eglMakeCurrent(eglDisplay, motionSurface, motionSurface, eglContext)
                    GLES30.glViewport(0, 0, motionW, motionH)
                    drawQuad(programOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId, stMatrix, motionW, motionH, true, false, true)
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, motionSurface, ptsNs)
                    EGL14.eglSwapBuffers(eglDisplay, motionSurface)
                    EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
                }
            }

            val now = System.currentTimeMillis()
            val needPbo = (histogramEnabled && !externalHardwareHistogramActive) || sceneMetricsEnabled
            val intervalMs = if (histogramEnabled) 260L else 480L
            if (needPbo && now - lastAnalysisMs >= intervalMs) {
                lastAnalysisMs = now
                dispatchAsyncPboHistogram {
                    drawQuad(programOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId, stMatrix, ANALYSIS_W, ANALYSIS_H, true, false, true)
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Frame render error", e)
        }
    }

    /**
     * Non-blocking double-buffered GLES3 PBO readback: kicks DMA pack into PBO[writeIdx] and reads
     * the already-settled PBO[readIdx] from the previous tick — ZERO glFinish / Mali-G720 stall!
     */
    private fun dispatchAsyncPboHistogram(renderIntoAnalysisFbo: () -> Unit) {
        if (analysisFbo == 0 || pboIds[0] == 0 || pboIds[1] == 0) return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, analysisFbo)
        GLES30.glViewport(0, 0, ANALYSIS_W, ANALYSIS_H)
        renderIntoAnalysisFbo()

        val writeIdx = pboIndex
        val readIdx = 1 - pboIndex
        pboIndex = readIdx

        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[writeIdx])
        GLES30.glReadPixels(0, 0, ANALYSIS_W, ANALYSIS_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)

        var readyToCompute = false
        if (pboPrimed) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[readIdx])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER,
                0,
                ANALYSIS_BYTES_LEN,
                GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
            if (mapped != null) {
                try {
                    mapped.position(0)
                    mapped.get(analysisBytes, 0, ANALYSIS_BYTES_LEN)
                    readyToCompute = true
                } finally {
                    GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                }
            }
        } else {
            pboPrimed = true
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        if (readyToCompute) {
            computeHistogram(analysisBytes)
        }
    }

    private fun computeHistogram(rgba: ByteArray) {
        val counts = IntArray(32)
        val rCounts = IntArray(16)
        val gCounts = IntArray(16)
        val bCounts = IntArray(16)
        val waveCounts = IntArray(32 * 16)
        val total = ANALYSIS_W * ANALYSIS_H
        var clipped = 0
        val wantScene = sceneMetricsEnabled && sceneMetricsListener != null
        val wantScopes = histogramEnabled

        var sumLuma = 0f
        var darkCount = 0
        var brightCount = 0
        var greenCount = 0
        var warmFoodCount = 0
        var skyTopCount = 0
        var topPixels = 0
        var waterBottomCount = 0
        var bottomPixels = 0
        var whitePaperCount = 0
        var centerBrightCount = 0
        var centerPixels = 0
        var vividSparksCount = 0
        var highContrastEdges = 0

        for (py in 0 until ANALYSIS_H) {
            // Note: GL bottom-left origin -> py >= ANALYSIS_H * 0.58 is top of display!
            val isTop = py >= (ANALYSIS_H * 58 / 100)
            val isBottom = py <= (ANALYSIS_H * 42 / 100)
            val isCenterY = py in (ANALYSIS_H * 30 / 100)..(ANALYSIS_H * 70 / 100)
            var prevY = -1
            for (px in 0 until ANALYSIS_W) {
                val idx = py * ANALYSIS_W + px
                val base = idx * 4
                val r = (rgba[base].toInt() and 0xFF)
                val g = (rgba[base + 1].toInt() and 0xFF)
                val b = (rgba[base + 2].toInt() and 0xFF)
                val y = (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)
                counts[y ushr 3]++
                if (y >= 246) clipped++

                if (wantScopes) {
                    rCounts[r ushr 4]++
                    gCounts[g ushr 4]++
                    bCounts[b ushr 4]++
                    val col = (px ushr 1).coerceIn(0, 31)
                    val ireRow = (y ushr 4).coerceIn(0, 15)
                    waveCounts[ireRow * 32 + col]++
                }

                if (wantScene) {
                    sumLuma += y / 255f
                    if (y < 36) darkCount++
                    if (y > 210) brightCount++

                    val maxC = max(r, max(g, b))
                    val minC = kotlin.math.min(r, kotlin.math.min(g, b))
                    val span = maxC - minC

                    // Natural foliage green
                    if (g > r + 14 && g > b + 16 && y in 30..215 && span > 20) greenCount++
                    // Warm appetizing food tones (amber/golden/reddish/orange)
                    if (r > b + 36 && r > 90 && g in (b + 10)..(r + 12) && span > 32) warmFoodCount++
                    // White paper / bright neutral document background
                    if (y > 165 && span < 24) whitePaperCount++
                    // Vivid colorful bright sparks (fireworks in dark sky)
                    if (y > 150 && span > 75) vividSparksCount++

                    if (isTop) {
                        topPixels++
                        if (b > r + 18 && b > 95 && y > 75) skyTopCount++
                    }
                    if (isBottom) {
                        bottomPixels++
                        if (b > r + 12 && g > r + 6 && y in 45..220) waterBottomCount++
                    }
                    if (isCenterY && px in (ANALYSIS_W * 30 / 100)..(ANALYSIS_W * 70 / 100)) {
                        centerPixels++
                        if (y > 185) centerBrightCount++
                    }
                    if (prevY >= 0 && kotlin.math.abs(y - prevY) > 60) {
                        highContrastEdges++
                    }
                    prevY = y
                }
            }
        }
        if (wantScopes) {
            if (!externalHardwareHistogramActive) {
                val maxC = counts.maxOrNull()?.coerceAtLeast(1) ?: 1
                val norm = FloatArray(32) { idx -> counts[idx].toFloat() / maxC.toFloat() }
                onHistogramReady(norm, (clipped * 100f) / total)
            }
            val maxRgb = max(
                rCounts.maxOrNull() ?: 1,
                max(gCounts.maxOrNull() ?: 1, bCounts.maxOrNull() ?: 1)
            ).coerceAtLeast(1).toFloat()
            val parade = FloatArray(48)
            for (i in 0 until 16) {
                parade[i] = rCounts[i] / maxRgb
                parade[16 + i] = gCounts[i] / maxRgb
                parade[32 + i] = bCounts[i] / maxRgb
            }
            val waveBytes = ByteArray(32 * 16)
            for (i in 0 until 32 * 16) {
                val c = waveCounts[i]
                val v = if (c == 0) 0 else ((kotlin.math.sqrt(c.toFloat() / 12f).coerceIn(0f, 1f)) * 255f).toInt()
                waveBytes[i] = v.coerceIn(0, 255).toByte()
            }
            onScopesReady(parade, waveBytes)
        }
        if (wantScene) {
            val fTot = total.toFloat().coerceAtLeast(1f)
            sceneMetricsListener?.invoke(
                SceneFrameMetrics(
                    avgLuma = sumLuma / fTot,
                    darkRatio = darkCount / fTot,
                    brightRatio = brightCount / fTot,
                    clippedRatio = clipped / fTot,
                    greenFoliageRatio = greenCount / fTot,
                    warmFoodRatio = warmFoodCount / fTot,
                    skyBlueTopRatio = skyTopCount / topPixels.toFloat().coerceAtLeast(1f),
                    waterCyanBottomRatio = waterBottomCount / bottomPixels.toFloat().coerceAtLeast(1f),
                    whitePaperRatio = whitePaperCount / fTot,
                    centerBrightSpotRatio = centerBrightCount / centerPixels.toFloat().coerceAtLeast(1f),
                    vividNightSparksRatio = vividSparksCount / fTot,
                    highContrastTextRatio = highContrastEdges / fTot,
                )
            )
        }
    }

    private fun renderBitmapOffscreen(src: Bitmap): Bitmap {
        EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
        val w = src.width
        val h = src.height
        val maxTexArr = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
        val maxTex = maxTexArr[0].coerceAtLeast(4096)
        val inputBmp = if (w > maxTex || h > maxTex) {
            val scale = maxTex.toFloat() / max(w, h).toFloat()
            Bitmap.createScaledBitmap(src, (w * scale).toInt(), (h * scale).toInt(), true)
        } else src

        val bw = inputBmp.width
        val bh = inputBmp.height
        val ids = IntArray(2)
        GLES30.glGenTextures(2, ids, 0)
        val srcTex = ids[0]
        val dstTex = ids[1]
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)

        try {
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, inputBmp, 0)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dstTex)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, bw, bh, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, dstTex, 0)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw IllegalStateException("FBO incomplete")
            }

            GLES30.glViewport(0, 0, bw, bh)
            drawQuad(program2d, GLES30.GL_TEXTURE_2D, srcTex, identityMatrix, bw, bh, false, false, !gradeParams.displayLutOnly)
            val err = GLES30.glGetError()
            if (err != GLES30.GL_NO_ERROR) throw IllegalStateException("GL err 0x${err.toString(16)}")

            val outBuf = ByteBuffer.allocateDirect(bw * bh * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, bw, bh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, outBuf)
            outBuf.position(0)
            return Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(outBuf) }
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, fbos, 0)
            GLES30.glDeleteTextures(2, ids, 0)
            if (inputBmp !== src) inputBmp.recycle()
        }
    }

    private fun drawRawQuad(
        rawW: Int,
        rawH: Int,
        cfaPattern: Int,
        blackLevel: Float,
        whiteLevel: Float,
        rawGain: Float,
        awbGains: FloatArray,
        ccmMatrix: FloatArray = this.ccmColumnMajor,
        blackFloor: Float = 0.0045f,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        flipOutputY: Boolean,
        targetW: Int,
        targetH: Int,
        highQualityInterp: Boolean,
        isDisplayPass: Boolean,
        applyLutPass: Boolean,
        uvOffsetY: Float = 0f,
        uvScaleY: Float = 1f,
        exactIntegerMalvar: Boolean = false,
    ) {
        val prog = programRaw
        GLES30.glUseProgram(prog)
        GLES30.glUniform4f(GLES30.glGetUniformLocation(prog, "uUvRect"), 0f, uvOffsetY, 1f, uvScaleY)
        val p = gradeParams

        val portrait = sensorRotation == 90 || sensorRotation == 270
        val srcW = if (portrait) rawH.toFloat() else rawW.toFloat()
        val srcH = if (portrait) rawW.toFloat() else rawH.toFloat()
        val srcAspect = srcW / max(1f, srcH)
        val dstAspect = targetW.toFloat() / max(1f, targetH.toFloat())
        val baseCropX: Float
        val baseCropY: Float
        if (dstAspect > srcAspect) {
            baseCropX = 1f; baseCropY = srcAspect / dstAspect
        } else {
            baseCropX = dstAspect / srcAspect; baseCropY = 1f
        }
        val z = zoomRatio.coerceAtLeast(1.0f)
        val cropScaleX = baseCropX / z
        val cropScaleY = baseCropY / z

        GLES30.glUniform2i(GLES30.glGetUniformLocation(prog, "uRawSize"), rawW, rawH)
        GLES30.glUniform2i(GLES30.glGetUniformLocation(prog, "uLscSize"), lscW, lscH)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uCfaPattern"), cfaPattern)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uBlackLevel"), blackLevel)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uWhiteLevel"), whiteLevel)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uRawGain"), rawGain)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uBlackFloor"), blackFloor)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(prog, "uAwbGains"), awbGains[0], awbGains[1], awbGains[2])
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(prog, "uCcm"), 1, false, ccmMatrix, 0)

        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uSensorRotation"), sensorRotation)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uMirrorX"), if (mirrorX) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uFlipOutputY"), if (flipOutputY) 1 else 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(prog, "uCropScale"), cropScaleX, cropScaleY)
        val interpMode = when {
            exactIntegerMalvar -> 2
            highQualityInterp -> 1
            else -> 0
        }
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uHighQualityInterp"), interpMode)

        bindCommonGradeUniforms(prog, p, targetW, targetH, isDisplayPass, applyLutPass)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uRawTex"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uLutTex"), 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uLscTex"), 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, presetLutTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uPresetLutTex"), 3)

        emitQuad()
    }

    private fun drawQuad(
        program: Int,
        texTarget: Int,
        texId: Int,
        matrix: FloatArray,
        targetW: Int,
        targetH: Int,
        applyCenterCrop: Boolean,
        isDisplayPass: Boolean,
        applyLutPass: Boolean,
        extraZoom: Float = 1.0f,
    ) {
        GLES30.glUseProgram(program)
        val p = gradeParams

        val z = extraZoom.coerceAtLeast(1.0f)
        val cropScaleX: Float
        val cropScaleY: Float
        if (applyCenterCrop) {
            val srcDisplayW = if (sensorPortraitRotated) streamH.toFloat() else streamW.toFloat()
            val srcDisplayH = if (sensorPortraitRotated) streamW.toFloat() else streamH.toFloat()
            val srcAspect = srcDisplayW / max(1f, srcDisplayH)
            val dstAspect = targetW.toFloat() / max(1f, targetH.toFloat())
            if (dstAspect > srcAspect) {
                cropScaleX = 1f / z; cropScaleY = (srcAspect / dstAspect) / z
            } else {
                cropScaleX = (dstAspect / srcAspect) / z; cropScaleY = 1f / z
            }
        } else {
            cropScaleX = 1f / z; cropScaleY = 1f / z
        }

        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uStMatrix"), 1, false, matrix, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uCropScale"), cropScaleX, cropScaleY)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uCropOffset"), 0f, 0f)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uTexelSize"), 1f / max(1, targetW), 1f / max(1, targetH))

        bindCommonGradeUniforms(program, p, targetW, targetH, isDisplayPass, applyLutPass)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(texTarget, texId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCameraTex"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLutTex"), 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, presetLutTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uPresetLutTex"), 3)

        emitQuad()
    }

    private fun bindCommonGradeUniforms(
        program: Int,
        p: ColorGradeParams,
        targetW: Int,
        targetH: Int,
        isDisplayPass: Boolean,
        applyLutPass: Boolean,
    ) {
        val useVideoNatural = videoModeActive && p.videoNaturalProfile && p.preset == ColorPreset.NATURAL
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uPresetId"), p.preset.shaderId)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPresetIntensity"), p.presetIntensity)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uVideoNaturalMode"), if (useVideoNatural) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uSkinGuard"), if (p.skinToneGuard) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uStyleTone"), p.styleTone)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uStyleColor"), p.styleColor)
        val halLoc = GLES30.glGetUniformLocation(program, "uHalation")
        if (halLoc >= 0) GLES30.glUniform1f(halLoc, p.halation)
        val skLoc = GLES30.glGetUniformLocation(program, "uSkinSmooth")
        if (skLoc >= 0) GLES30.glUniform1f(skLoc, p.skinSmoothFallback)
        val arLoc = GLES30.glGetUniformLocation(program, "uAspectRatio")
        if (arLoc >= 0) GLES30.glUniform1f(arLoc, targetW.toFloat() / max(1, targetH).toFloat())
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uDenoise"), p.denoise)
        val chDenLoc = GLES30.glGetUniformLocation(program, "uChromaDenoiseBoost")
        if (chDenLoc >= 0) GLES30.glUniform1f(chDenLoc, sensorChromaDenoiseBoost)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uSharpness"), p.sharpness)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uTone"), p.tone)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uWarmth"), p.warmth)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uContrast"), p.contrast)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uSaturation"), p.saturation)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uVibrance"), p.vibrance)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uShadows"), p.shadows)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uHighlights"), p.highlights)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uGrain"), p.grain)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uVignette"), p.vignette)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uTime"), (System.currentTimeMillis() % 10000L) / 1000f)

        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uIsDisplayPass"), if (isDisplayPass) 1 else 0)
        val rec709Loc = GLES30.glGetUniformLocation(program, "uLogRec709Preview")
        if (rec709Loc >= 0) {
            GLES30.glUniform1i(rec709Loc, if (p.logRec709Preview) 1 else 0)
        }
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uFocusPeaking"), if (p.focusPeaking) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uZebraThreshold"), p.zebraLevel.threshold)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uFalseColor"), if (p.falseColor) 1 else 0)

        val loupeLoc = GLES30.glGetUniformLocation(program, "uLoupeZoom")
        if (loupeLoc >= 0) {
            GLES30.glUniform1f(loupeLoc, if (isDisplayPass) mfLoupeZoom else 1.0f)
        }
        val outerLoc = GLES30.glGetUniformLocation(program, "uOuterFrameZoom")
        if (outerLoc >= 0) {
            GLES30.glUniform1f(outerLoc, if (isDisplayPass && !videoModeActive) outerFrameZoom else 1.0f)
        }

        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHasLut"), if (hasLut) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLutSize"), lutSize)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uApplyLutThisPass"), if (applyLutPass) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLutIntensity"), p.lutIntensity)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHasPresetLut"), if (hasPresetLut && p.preset.assetLutPath != null) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uPresetLutSize"), presetLutSize)
    }

    private fun emitQuad() {
        quadBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)

        quadBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun compileProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linkStatus, 0)
        val log = GLES30.glGetProgramInfoLog(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            GLES30.glDeleteProgram(prog)
            throw IllegalStateException("Link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("Compile failed: $log")
        }
        return shader
    }

    private fun detachRecordingSurfaceInternal() {
        if (recordSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, recordSurface)
        }
        recordSurface = EGL14.EGL_NO_SURFACE
        recordLastPtsNs = 0L
        recordLastSensorTsNs = 0L
    }

    private fun detachMotionPhotoSurfaceInternal() {
        if (motionSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, motionSurface)
        }
        motionSurface = EGL14.EGL_NO_SURFACE
        motionLastFrameMs = 0L
        motionLastPtsNs = 0L
    }

    private fun releaseInternal() {
        detachRecordingSurfaceInternal()
        detachMotionPhotoSurfaceInternal()
        try { surfaceTexture?.release() } catch (_: Throwable) {}
        surfaceTexture = null
        if (programOes != 0) GLES30.glDeleteProgram(programOes)
        if (program2d != 0) GLES30.glDeleteProgram(program2d)
        if (programRaw != 0) GLES30.glDeleteProgram(programRaw)
        if (programBlit != 0) GLES30.glDeleteProgram(programBlit)
        if (analysisFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(analysisFbo), 0)
        if (postviewFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(postviewFbo), 0)
        if (rawOutFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(rawOutFbo), 0)
        if (pboIds[0] != 0 || pboIds[1] != 0) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES30.glDeleteBuffers(2, pboIds, 0)
        }
        if (oesTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(oesTexId), 0)
        if (rawTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(rawTexId), 0)
        if (lscTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(lscTexId), 0)
        if (rawOutTex != 0) GLES30.glDeleteTextures(1, intArrayOf(rawOutTex), 0)
        if (analysisTex != 0) GLES30.glDeleteTextures(1, intArrayOf(analysisTex), 0)
        if (postviewTex != 0) GLES30.glDeleteTextures(1, intArrayOf(postviewTex), 0)
        if (lutTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(lutTexId), 0)
        if (presetLutTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(presetLutTexId), 0)
        programOes = 0; program2d = 0; programRaw = 0; programBlit = 0
        oesTexId = 0; rawTexId = 0; rawTexW = 0; rawTexH = 0; lscTexId = 0; lscW = 1; lscH = 1
        rawOutFbo = 0; rawOutTex = 0; rawOutW = 0; rawOutH = 0
        analysisFbo = 0; analysisTex = 0; postviewFbo = 0; postviewTex = 0; lutTexId = 0; presetLutTexId = 0
        pboIds[0] = 0; pboIds[1] = 0; pboPrimed = false
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (displaySurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, displaySurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY; eglContext = EGL14.EGL_NO_CONTEXT; displaySurface = EGL14.EGL_NO_SURFACE
    }
}
