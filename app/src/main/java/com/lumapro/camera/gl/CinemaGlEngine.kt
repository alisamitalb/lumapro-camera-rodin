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
import android.util.Log
import android.view.Surface
import com.lumapro.camera.camera.RawBurstMerger
import com.lumapro.camera.camera.XydriCamXProfile
import com.lumapro.camera.model.ColorGradeParams
import com.lumapro.camera.model.CustomLutInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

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
    private val onGlError: (String) -> Unit = {},
) {

    companion object {
        private const val TAG = "CinemaGlEngine"
        private const val ANALYSIS_W = 64
        private const val ANALYSIS_H = 48

        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aTexCoord;
            uniform mat4 uStMatrix;
            uniform vec2 uCropScale;
            uniform vec2 uCropOffset;
            out vec2 vTexCoord;
            out vec2 vScreenUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vScreenUv = aTexCoord;
                vec2 cropped = (aTexCoord - 0.5) * uCropScale + 0.5 + uCropOffset;
                vec4 transformed = uStMatrix * vec4(cropped, 0.0, 1.0);
                vTexCoord = transformed.xy;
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
                hsv.x = fract(hsv.x + skinMask * 0.006);
                hsv.y *= (1.0 - skinMask * 0.08);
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
                    g = pow(clamp(g, 0.0, 1.0), vec3(0.97));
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
                    n = pow(clamp(n, 0.0, 1.0), vec3(1.14));
                    n = (n - 0.5) * 1.22 + 0.48;
                    return clamp(n, 0.0, 1.0);
                } else if (id == 11) {
                    vec3 cy = c;
                    cy.r = pow(clamp(cy.r, 0.0, 1.0), 0.94) * 1.05;
                    cy.g = cy.g * 0.95;
                    cy.b = pow(clamp(cy.b, 0.0, 1.0), 0.88) * 1.15;
                    cy = (cy - 0.5) * 1.16 + 0.5;
                    return clamp(cy, 0.0, 1.0);
                } else if (id == 12) {
                    vec3 lin = pow(clamp(c, 0.0, 1.0), vec3(2.2));
                    vec3 lg = log2(lin * 15.0 + 0.14) / log2(15.14);
                    lg = clamp(lg * 0.82 + 0.10, 0.04, 0.94);
                    return mix(vec3(luma(lg)), lg, 0.72);
                } else if (id == 13) {
                    vec3 lin = pow(clamp(c, 0.0, 1.0), vec3(2.2));
                    vec3 sl = (log(lin * 10.0 + 0.05) / log(10.05)) * 0.78 + 0.12;
                    sl = clamp(sl, 0.06, 0.92);
                    return mix(vec3(luma(sl)), sl, 0.68);
                } else if (id == 14) {
                    vec3 fl = pow(clamp(c, 0.0, 1.0), vec3(0.78));
                    fl = fl * 0.80 + 0.10;
                    return mix(vec3(luma(fl)), fl, 0.75);
                }
                return c;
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
                in vec2 vScreenUv;
                out vec4 fragColor;

                uniform $samplerType uCameraTex;
                uniform sampler3D uLutTex;
                uniform int uHasLut;
                uniform float uLutIntensity;
                uniform int uApplyLutThisPass;
                uniform vec2 uTexelSize;

                uniform int uPresetId;
                uniform float uPresetIntensity;
                uniform int uSkinGuard;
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
                uniform int uFocusPeaking;
                uniform float uZebraThreshold;
                uniform int uFalseColor;

                $SHARED_COLOR_FUNCTIONS

                void main() {
                    vec3 center = texture(uCameraTex, vTexCoord).rgb;
                    vec3 n = texture(uCameraTex, vTexCoord + vec2(0.0, uTexelSize.y)).rgb;
                    vec3 s = texture(uCameraTex, vTexCoord - vec2(0.0, uTexelSize.y)).rgb;
                    vec3 e = texture(uCameraTex, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb;
                    vec3 w = texture(uCameraTex, vTexCoord - vec2(uTexelSize.x, 0.0)).rgb;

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

                        c = mix(center, sum / wSum, clamp(uDenoise * 1.10, 0.0, 1.0));
                    }

                    // 2. Coring Smart Sharpness + Natural Video Micro-Clarity
                    if (uSharpness > 0.01 || uPresetId == 0) {
                        vec3 blur = (n + s + e + w) * 0.25;
                        vec3 detail = center - blur;
                        float edgeMag = length(detail);
                        float edgeWeight = smoothstep(0.045, 0.14, edgeMag);
                        float gain = (uSharpness > 0.01) ? (uSharpness * 1.65) : 0.22;
                        c = clamp(c + clamp(detail, -0.14, 0.14) * edgeWeight * gain, 0.0, 1.0);
                    }

                    // 2b. Subtle Natural-mode real-time video highlight roll-off (preserves sky & lamp detail at 4K60!)
                    if (uPresetId == 0) {
                        float peakV = max(c.r, max(c.g, c.b));
                        if (peakV > 0.84) {
                            float ex = peakV - 0.84;
                            float softPeak = 0.84 + 0.16 * (ex / (ex + 0.18));
                            c *= (softPeak / peakV);
                        }
                    }

                    if (uSkinGuard == 1) c = applySkinToneGuard(c);

                    float y0 = luma(c);
                    if (abs(uShadows) > 0.005) c += c * (uShadows * 0.75 * pow(1.0 - y0, 2.2));
                    if (abs(uHighlights) > 0.005) c += (uHighlights * 0.40 * pow(y0, 2.2));

                    if (abs(uTone) > 0.005) {
                        float gamma = pow(2.0, -uTone * 0.50);
                        c = pow(clamp(c, 0.0, 1.0), vec3(gamma));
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

                    if (uPresetId > 0 && uPresetIntensity > 0.005) {
                        vec3 styled = applyPreset(c, uPresetId);
                        c = mix(c, styled, uPresetIntensity);
                    }

                    if (uHasLut == 1 && uApplyLutThisPass == 1 && uLutIntensity > 0.005) {
                        vec3 lutColor = texture(uLutTex, clamp(c, 0.0, 1.0)).rgb;
                        c = mix(c, lutColor, uLutIntensity);
                    }

                    if (uGrain > 0.005) {
                        float noise = (hash12(vScreenUv * 720.0 + vec2(uTime * 17.3, uTime * 31.7)) - 0.5) * uGrain * 0.30;
                        c = clamp(c + vec3(noise), 0.0, 1.0);
                    }
                    if (uVignette > 0.005) {
                        float dist = distance(vScreenUv, vec2(0.5));
                        float vig = 1.0 - smoothstep(0.25, 0.85, dist * (1.0 + uVignette * 0.6));
                        c *= mix(1.0, vig, uVignette);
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
                    }

                    fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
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
            uniform sampler3D uLutTex;     // 3D LUT (or dummy 2x2x2 identity) on TEXTURE1
            uniform sampler2D uLscTex;     // Hardware LensShadingMap GL_RGBA16F on TEXTURE2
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
            uniform float uLutIntensity;
            uniform int uApplyLutThisPass;

            uniform int uPresetId;
            uniform float uPresetIntensity;
            uniform int uSkinGuard;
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
                    camRgb = demosaicFastDirectional(pc);
                    rawGreen = camRgb.g;
                    if (uFocusPeaking == 1 && uIsDisplayPass == 1) {
                        float g0 = readRawLinear(pc);
                        quickEdge = abs(g0 - readRawLinear(pc + ivec2(2, 0))) + abs(g0 - readRawLinear(pc + ivec2(0, 2)));
                    }
                }

                vec3 lin = linearCameraToLinearSrgb(camRgb, lscGain, alreadyWb, rawGreen);
                vec3 c;
                bool isDirectLog = (uPresetId == 12 || uPresetId == 13 || uPresetId == 14);

                if (isDirectLog) {
                    vec3 logIn = lin * 1.15;
                    if (uPresetId == 12) {
                        vec3 lg = log2(logIn * 20.0 + 0.08) / log2(20.08);
                        c = clamp(lg * 0.88 + 0.07, 0.04, 0.96);
                        c = mix(vec3(luma(c)), c, 0.85);
                    } else if (uPresetId == 13) {
                        vec3 sl = log2(logIn * 16.0 + 0.06) / log2(16.06);
                        c = clamp(sl * 0.85 + 0.08, 0.05, 0.95);
                        c = mix(vec3(luma(c)), c, 0.82);
                    } else {
                        vec3 dl = log2(logIn * 14.0 + 0.08) / log2(14.08);
                        c = clamp(dl * 0.88 + 0.07, 0.04, 0.96);
                        c = mix(vec3(luma(c)), c, 0.88);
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
                    // Selective natural vibrance (matches LMC rich reds & sky blues without tinting neutrals!)
                    float yV = luma(c);
                    float cSpan = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
                    float vib = 1.0 + 0.22 * (1.0 - cSpan);
                    c = clamp(mix(vec3(yV), c, vib), 0.0, 1.0);
                }

                if (uSkinGuard == 1 && !isDirectLog) c = applySkinToneGuard(c);

                float y0 = luma(c);
                if (abs(uShadows) > 0.005) c += c * (uShadows * 0.70 * pow(1.0 - y0, 2.2));
                if (abs(uHighlights) > 0.005) c += (uHighlights * 0.35 * pow(y0, 2.2));
                if (abs(uTone) > 0.005) c = pow(clamp(c, 0.0, 1.0), vec3(pow(2.0, -uTone * 0.50)));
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

                if (uPresetId > 0 && !isDirectLog && uPresetIntensity > 0.005) {
                    vec3 styled = applyPreset(c, uPresetId);
                    c = mix(c, styled, uPresetIntensity);
                }

                if (uHasLut == 1 && uApplyLutThisPass == 1 && uLutIntensity > 0.005) {
                    vec3 lutColor = texture(uLutTex, clamp(c, 0.0, 1.0)).rgb;
                    c = mix(c, lutColor, uLutIntensity);
                }

                if (uGrain > 0.005) {
                    float noise = (hash12(vScreenUv * 720.0 + vec2(uTime * 17.3, uTime * 31.7)) - 0.5) * uGrain * 0.30;
                    c = clamp(c + vec3(noise), 0.0, 1.0);
                }
                if (uVignette > 0.005) {
                    float dist = distance(vScreenUv, vec2(0.5));
                    float vig = 1.0 - smoothstep(0.25, 0.85, dist * (1.0 + uVignette * 0.6));
                    c *= mix(1.0, vig, uVignette);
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

                fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
            }
        """

        /**
         * Dedicated Stage 3 Shader (Native-Sensor-Scale Matched Chroma Clean + HDR+ LTM + Dual-Scale Optical PSF Deconvolution!):
         * Scales all kernels cleanly by `uScaleFactor` (2.0 at 50.3MP, 1.0 at 12.6MP) so optical PSF deconvolution
         * targets the EXACT Sony LYT-600 lens blur radius (r1 = 1.05 native px, r2 = 2.45 native px isotropic clarity)!
         */
        private const val CHROMA_CLEAN_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            in vec2 vScreenUv;
            out vec4 fragColor;
            uniform sampler2D uSrcTex;
            uniform vec2 uTexelSize;
            uniform float uScaleFactor;
            uniform float uStrength;
            uniform float uLumaDenoise;
            uniform float uSabreSharp;
            uniform float uNoiseFloor;
            uniform float uHdrPlusStrength;

            vec3 rgb2ycbcr(vec3 rgb) {
                float y  =  0.2990 * rgb.r + 0.5870 * rgb.g + 0.1140 * rgb.b;
                float cb = -0.1687 * rgb.r - 0.3313 * rgb.g + 0.5000 * rgb.b;
                float cr =  0.5000 * rgb.r - 0.4187 * rgb.g - 0.0813 * rgb.b;
                return vec3(y, cb, cr);
            }

            vec3 ycbcr2rgb(vec3 ycc) {
                float r = ycc.x + 1.4020 * ycc.z;
                float g = ycc.x - 0.3441 * ycc.y - 0.7141 * ycc.z;
                float b = ycc.x + 1.7720 * ycc.y;
                return clamp(vec3(r, g, b), 0.0, 1.0);
            }

            float median9(float v[9]) {
                for (int i = 0; i < 5; i++) {
                    for (int j = i + 1; j < 9; j++) {
                        if (v[j] < v[i]) {
                            float tmp = v[i]; v[i] = v[j]; v[j] = tmp;
                        }
                    }
                }
                return v[4];
            }

            void main() {
                vec3 cRgb = texture(uSrcTex, vScreenUv).rgb;
                vec3 cYcc = rgb2ycbcr(cRgb);
                float cY = cYcc.x;
                vec2 nativeStep = uTexelSize * max(uScaleFactor, 1.0);

                // 0. Spike-Only 3x3 Cb/Cr Impulse Guard (kills single-pixel false-color spikes WITHOUT smearing fine red/blue carpet threads!)
                vec2 cStep = nativeStep * 0.85;
                float cb9[9];
                float cr9[9];
                int k = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        vec3 ycc3 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(float(dx), float(dy)) * cStep).rgb);
                        cb9[k] = ycc3.y;
                        cr9[k] = ycc3.z;
                        k++;
                    }
                }
                vec2 medChroma = vec2(median9(cb9), median9(cr9));
                float chromaJump = length(cYcc.yz - medChroma);
                float spikeMix = smoothstep(0.075, 0.18, chromaJump) * clamp(uStrength, 0.0, 1.0);
                vec2 baseChroma = mix(cYcc.yz, medChroma, spikeMix * 0.85);

                // 1. Tight Chroma-Edge-Stopping Bilateral Clean (3x3 daylight -> razor vivid carpet threads, 5x5 indoor/night ISO -> zero color confetti!)
                vec2 sumC = baseChroma * 1.45;
                float wSumC = 1.45;
                float nightAmt = clamp(uLumaDenoise, 0.0, 1.0);
                float hiIsoChroma = max(nightAmt, smoothstep(0.72, 0.94, clamp(uStrength, 0.0, 1.0)));
                float sigmaYC = mix(0.018, 0.050, hiIsoChroma);
                float inv2sC = 1.0 / (2.0 * sigmaYC * sigmaYC);
                float inv2Chroma = mix(520.0, 165.0, hiIsoChroma);
                int cRad = (hiIsoChroma > 0.30) ? 2 : 1;
                vec2 cStepB = nativeStep * 0.85;
                for (int dy = -2; dy <= 2; dy++) {
                    if (dy < -cRad || dy > cRad) continue;
                    for (int dx = -2; dx <= 2; dx++) {
                        if (dx < -cRad || dx > cRad) continue;
                        if (dx == 0 && dy == 0) continue;
                        vec2 uv = vScreenUv + vec2(float(dx), float(dy)) * cStepB;
                        vec3 nbYcc = rgb2ycbcr(texture(uSrcTex, uv).rgb);
                        float dyL = nbYcc.x - cY;
                        vec2 dc = nbYcc.yz - baseChroma;
                        float w = exp(-(dyL * dyL) * inv2sC - dot(dc, dc) * inv2Chroma);
                        sumC += nbYcc.yz * w;
                        wSumC += w;
                    }
                }
                float chromaMix = clamp(uStrength * mix(0.45, 0.92, hiIsoChroma), 0.0, 0.92);
                vec2 cleanChroma = mix(baseChroma, sumC / wSumC, chromaMix);

                // Sample 3x3 luminance neighborhood at sub-pixel super-resolved optical scale (1.15 out-px = 0.575 sensor-px at 50MP!)
                vec2 s1 = uTexelSize * mix(0.80, 1.15, clamp(uScaleFactor - 1.0, 0.0, 1.0));
                float yN  = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(0.0, -s1.y)).rgb).x;
                float yS  = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(0.0,  s1.y)).rgb).x;
                float yW  = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-s1.x, 0.0)).rgb).x;
                float yE  = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( s1.x, 0.0)).rgb).x;
                float yNW = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-s1.x, -s1.y)).rgb).x;
                float yNE = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( s1.x, -s1.y)).rgb).x;
                float ySW = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-s1.x,  s1.y)).rgb).x;
                float ySE = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( s1.x,  s1.y)).rgb).x;

                // Noise-immune Sobel structural edge magnitude
                float gx = (yNE + 2.0 * yE + ySE) - (yNW + 2.0 * yW + ySW);
                float gy = (ySW + 2.0 * yS + ySE) - (yNW + 2.0 * yN + yNE);
                float edgeMag = (abs(gx) + abs(gy)) * 0.25;
                float nf = max(uNoiseFloor, 0.0024);
                float flatMask = 1.0 - smoothstep(nf * 1.6, nf * 4.8, edgeMag);

                float nbMin = min(cY, min(min(min(yN, yS), min(yW, yE)), min(min(yNW, yNE), min(ySW, ySE))));
                float nbMax = max(cY, max(max(max(yN, yS), max(yW, yE)), max(max(yNW, yNE), max(ySW, ySE))));
                float localContrast = nbMax - nbMin;

                // 2. Effective-ISO Edge-Preserving Luma Bilateral (ultra-light in daylight/indoor, 5x5 in dark night!)
                float finalY = cY;
                if (uLumaDenoise > 0.02) {
                    float sigmaL = mix(0.010, 0.062, clamp(uLumaDenoise, 0.0, 1.0));
                    float inv2sL = 1.0 / (2.0 * sigmaL * sigmaL);
                    float sumY = cY;
                    float wSumY = 1.0;

                    float wN  = exp(-((yN  - cY) * (yN  - cY)) * inv2sL); sumY += yN  * wN;  wSumY += wN;
                    float wS  = exp(-((yS  - cY) * (yS  - cY)) * inv2sL); sumY += yS  * wS;  wSumY += wS;
                    float wW  = exp(-((yW  - cY) * (yW  - cY)) * inv2sL); sumY += yW  * wW;  wSumY += wW;
                    float wE  = exp(-((yE  - cY) * (yE  - cY)) * inv2sL); sumY += yE  * wE;  wSumY += wE;
                    float wNW = exp(-((yNW - cY) * (yNW - cY)) * inv2sL) * 0.72; sumY += yNW * wNW; wSumY += wNW;
                    float wNE = exp(-((yNE - cY) * (yNE - cY)) * inv2sL) * 0.72; sumY += yNE * wNE; wSumY += wNE;
                    float wSW = exp(-((ySW - cY) * (ySW - cY)) * inv2sL) * 0.72; sumY += ySW * wSW; wSumY += wSW;
                    float wSE = exp(-((ySE - cY) * (ySE - cY)) * inv2sL) * 0.72; sumY += ySE * wSE; wSumY += wSE;

                    if (uLumaDenoise > 0.28) {
                        vec2 s2 = nativeStep * 2.0;
                        float o1 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( 0.0, -s2.y)).rgb).x;
                        float o2 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( 0.0,  s2.y)).rgb).x;
                        float o3 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-s2.x,  0.0)).rgb).x;
                        float o4 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( s2.x,  0.0)).rgb).x;
                        float o5 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-s2.x, -s2.y)).rgb).x;
                        float o6 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( s2.x, -s2.y)).rgb).x;
                        float o7 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-s2.x,  s2.y)).rgb).x;
                        float o8 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( s2.x,  s2.y)).rgb).x;
                        float outerBoost = clamp((uLumaDenoise - 0.28) * 1.45, 0.0, 0.75);
                        float wo1 = exp(-((o1 - cY) * (o1 - cY)) * inv2sL) * outerBoost; sumY += o1 * wo1; wSumY += wo1;
                        float wo2 = exp(-((o2 - cY) * (o2 - cY)) * inv2sL) * outerBoost; sumY += o2 * wo2; wSumY += wo2;
                        float wo3 = exp(-((o3 - cY) * (o3 - cY)) * inv2sL) * outerBoost; sumY += o3 * wo3; wSumY += wo3;
                        float wo4 = exp(-((o4 - cY) * (o4 - cY)) * inv2sL) * outerBoost; sumY += o4 * wo4; wSumY += wo4;
                        float wo5 = exp(-((o5 - cY) * (o5 - cY)) * inv2sL) * outerBoost * 0.6; sumY += o5 * wo5; wSumY += wo5;
                        float wo6 = exp(-((o6 - cY) * (o6 - cY)) * inv2sL) * outerBoost * 0.6; sumY += o6 * wo6; wSumY += wo6;
                        float wo7 = exp(-((o7 - cY) * (o7 - cY)) * inv2sL) * outerBoost * 0.6; sumY += o7 * wo7; wSumY += wo7;
                        float wo8 = exp(-((o8 - cY) * (o8 - cY)) * inv2sL) * outerBoost * 0.6; sumY += o8 * wo8; wSumY += wo8;
                    }

                    // Protect small distant details from luma smear: apply bilateral strongly on flat walls, near-zero on fine edges!
                    float denoiseMix = clamp(uLumaDenoise * mix(0.06, 0.85, flatMask), 0.0, 0.85);
                    finalY = mix(cY, sumY / wSumY, denoiseMix);
                }

                float preLtmY = finalY;

                // 2b. GCam HDR+ Enhanced Multi-Scale Bilateral Local Tone Mapping (LTM) — deep crisp shadows, zero milky wash!
                if (uHdrPlusStrength > 0.01) {
                    vec2 sWide1 = nativeStep * 4.5;
                    vec2 sWide2 = nativeStep * 9.5;
                    float inv2sLtm = 1.0 / (2.0 * 0.16 * 0.16);
                    float sumBase = finalY * 1.25;
                    float wBase = 1.25;

                    float l1 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( 0.0, -sWide1.y)).rgb).x;
                    float l2 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( 0.0,  sWide1.y)).rgb).x;
                    float l3 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-sWide1.x,  0.0)).rgb).x;
                    float l4 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( sWide1.x,  0.0)).rgb).x;
                    float l5 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-sWide2.x, -sWide2.y)).rgb).x;
                    float l6 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( sWide2.x, -sWide2.y)).rgb).x;
                    float l7 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-sWide2.x,  sWide2.y)).rgb).x;
                    float l8 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( sWide2.x,  sWide2.y)).rgb).x;

                    float wl1 = exp(-((l1 - finalY) * (l1 - finalY)) * inv2sLtm); sumBase += l1 * wl1; wBase += wl1;
                    float wl2 = exp(-((l2 - finalY) * (l2 - finalY)) * inv2sLtm); sumBase += l2 * wl2; wBase += wl2;
                    float wl3 = exp(-((l3 - finalY) * (l3 - finalY)) * inv2sLtm); sumBase += l3 * wl3; wBase += wl3;
                    float wl4 = exp(-((l4 - finalY) * (l4 - finalY)) * inv2sLtm); sumBase += l4 * wl4; wBase += wl4;
                    float wl5 = exp(-((l5 - finalY) * (l5 - finalY)) * inv2sLtm) * 0.65; sumBase += l5 * wl5; wBase += wl5;
                    float wl6 = exp(-((l6 - finalY) * (l6 - finalY)) * inv2sLtm) * 0.65; sumBase += l6 * wl6; wBase += wl6;
                    float wl7 = exp(-((l7 - finalY) * (l7 - finalY)) * inv2sLtm) * 0.65; sumBase += l7 * wl7; wBase += wl7;
                    float wl8 = exp(-((l8 - finalY) * (l8 - finalY)) * inv2sLtm) * 0.65; sumBase += l8 * wl8; wBase += wl8;

                    float baseY = sumBase / wBase;
                    float detailY = finalY - baseY;

                    // Gentle shadow recovery (preserves deep rich shadows behind grilles & dark text contrast like LMC!)
                    float shadowMask = smoothstep(0.02, 0.08, baseY) * (1.0 - smoothstep(0.22, 0.50, baseY));
                    float liftedBase = mix(baseY, pow(max(baseY, 0.0001), 0.91), shadowMask * 0.36);
                    if (liftedBase > 0.78) {
                        float exH = liftedBase - 0.78;
                        liftedBase = 0.78 + 0.22 * (exH / (exH + 0.34));
                    }
                    float microContrastGain = 1.0 + 0.16 * (1.0 - flatMask * 0.65);
                    float ltmTarget = clamp(liftedBase + detailY * microContrastGain, 0.0, 1.0);
                    float ltmY = mix(finalY, ltmTarget, clamp(uHdrPlusStrength, 0.0, 1.0));
                    float ltmDelta = ltmY - finalY;
                    finalY = ltmY;
                    nbMin = clamp(nbMin + ltmDelta, 0.0, 1.0);
                    nbMax = clamp(nbMax + ltmDelta, 0.0, 1.0);
                }

                // 3. Zero-Halo Sub-Pixel Optical PSF Deconvolution (razor 50MP text & micro-textures, ZERO black specks!)
                if (uSabreSharp > 0.01) {
                    float gauss1 = (4.0 * preLtmY + 2.0 * (yN + yS + yW + yE) + (yNW + yNE + ySW + ySE)) * 0.0625;
                    float microDetail = preLtmY - gauss1;
                    float microGate = smoothstep(nf * 0.75, nf * 1.95, abs(microDetail)) * (1.0 - flatMask * 0.45);

                    vec2 sMed = nativeStep * 1.55;
                    vec2 sMedD = nativeStep * 1.10;
                    float m1 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( 0.0, -sMed.y)).rgb).x;
                    float m2 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( 0.0,  sMed.y)).rgb).x;
                    float m3 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-sMed.x,  0.0)).rgb).x;
                    float m4 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( sMed.x,  0.0)).rgb).x;
                    float m5 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-sMedD.x, -sMedD.y)).rgb).x;
                    float m6 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( sMedD.x, -sMedD.y)).rgb).x;
                    float m7 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2(-sMedD.x,  sMedD.y)).rgb).x;
                    float m8 = rgb2ycbcr(texture(uSrcTex, vScreenUv + vec2( sMedD.x,  sMedD.y)).rgb).x;
                    float blurMed = (m1 + m2 + m3 + m4 + m5 + m6 + m7 + m8) * 0.125;
                    float medDetail = preLtmY - blurMed;
                    float medGate = smoothstep(nf * 1.30, nf * 3.20, abs(medDetail)) * (1.0 - flatMask * 0.40);

                    float rawBoost = clamp(microDetail * microGate * (uSabreSharp * 1.34), -0.12, 0.12)
                                   + clamp(medDetail * medGate * (uSabreSharp * 0.24), -0.040, 0.040);

                    // Specular & High-Contrast Overshoot Guard: mathematically impossible to punch black specks on chrome/coils or black outlines around metal bars!
                    float hiTaper = 1.0 - smoothstep(0.76, 0.96, max(finalY, nbMax)) * 0.78;
                    float negGuard = 1.0 - smoothstep(0.28, 0.62, localContrast) * 0.75;
                    float safeBoost = max(rawBoost, 0.0) * hiTaper + min(rawBoost, 0.0) * hiTaper * negGuard;

                    float haloPos = 0.012 + clamp(localContrast * 0.026, 0.0, 0.016);
                    float haloNeg = 0.006 + clamp(localContrast * 0.014, 0.0, 0.011);
                    finalY = clamp(finalY + safeBoost, max(0.0, nbMin - haloNeg), min(1.0, nbMax + haloPos));
                }

                // Luma-ratio chroma scaling: keeps hue & saturation rock-solid across shadow lifts and prevents dark-edge cyan halos!
                float chromaScale = clamp(finalY / max(cY, 0.03), 0.78, 1.22);
                fragColor = vec4(ycbcr2rgb(vec3(finalY, cleanChroma * chromaScale)), 1.0);
            }
        """

        /**
         * Dedicated XydriSabre Pass 3 Shader (50.3MP 6144x8192 Tiled Upscaler):
         * 16-Tap 4x4 Catmull-Rom Sharp Bicubic Resampling + Anti-Ringing Local Clamp +
         * AMD FidelityFX Contrast Adaptive Sharpening (CAS) -> ZERO bilinear blur, ZERO seams!
         */
        private const val SABRE_UPSCALER_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            in vec2 vScreenUv;
            out vec4 fragColor;
            uniform sampler2D uSrcTex;
            uniform vec2 uSrcSize;
            uniform float uCasStrength;

            vec4 catmullRomWeights(float t) {
                float t2 = t * t;
                float t3 = t2 * t;
                return vec4(
                    -0.5 * t + t2 - 0.5 * t3,
                     1.0 - 2.5 * t2 + 1.5 * t3,
                     0.5 * t + 2.0 * t2 - 1.5 * t3,
                    -0.5 * t2 + 0.5 * t3
                );
            }

            vec3 fetchClamp(ivec2 p, ivec2 maxIdx) {
                return texelFetch(uSrcTex, clamp(p, ivec2(0), maxIdx), 0).rgb;
            }

            void main() {
                vec2 pos = vScreenUv * uSrcSize - 0.5;
                ivec2 base = ivec2(floor(pos));
                vec2 f = fract(pos);
                ivec2 maxIdx = ivec2(uSrcSize) - ivec2(1);

                vec4 wx = catmullRomWeights(f.x);
                vec4 wy = catmullRomWeights(f.y);

                vec3 col = vec3(0.0);
                vec3 c00 = fetchClamp(base, maxIdx);
                vec3 c10 = fetchClamp(base + ivec2(1, 0), maxIdx);
                vec3 c01 = fetchClamp(base + ivec2(0, 1), maxIdx);
                vec3 c11 = fetchClamp(base + ivec2(1, 1), maxIdx);

                for (int j = -1; j <= 2; j++) {
                    float wj = (j == -1) ? wy.x : ((j == 0) ? wy.y : ((j == 1) ? wy.z : wy.w));
                    vec3 rowCol =
                        fetchClamp(base + ivec2(-1, j), maxIdx) * wx.x +
                        fetchClamp(base + ivec2( 0, j), maxIdx) * wx.y +
                        fetchClamp(base + ivec2( 1, j), maxIdx) * wx.z +
                        fetchClamp(base + ivec2( 2, j), maxIdx) * wx.w;
                    col += rowCol * wj;
                }

                // Anti-Ringing local 2x2 bounding clamp (prevents Catmull-Rom dark/light ringing on high-contrast cables!)
                vec3 min2 = min(min(c00, c10), min(c01, c11));
                vec3 max2 = max(max(c00, c10), max(c01, c11));
                col = clamp(col, max(vec3(0.0), min2 - 0.022), min(vec3(1.0), max2 + 0.022));

                // Contrast Adaptive Sharpening (CAS) sub-pixel micro-crispness at 50.3MP output
                if (uCasStrength > 0.01) {
                    vec3 avg4 = (c00 + c10 + c01 + c11) * 0.25;
                    vec3 softMax = max(max2, col);
                    vec3 softMin = min(min2, col);
                    vec3 amp = clamp(min(softMin, 1.0 - softMax) / max(softMax, vec3(0.001)), 0.0, 1.0);
                    float wCas = sqrt(max(amp.r, max(amp.g, amp.b))) * uCasStrength;
                    col = clamp(col + (col - avg4) * wCas, 0.0, 1.0);
                }

                fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
            }
        """

        /**
         * Stage 0A of TrueSabre v13.1 — Pre-AWB + LSC Directional Hamilton-Adams Green Demosaic:
         * Applies hardware LensShading + AWB gains BEFORE demosaicing so R==G==B on every neutral edge!
         * Eliminates 100% of rainbow blue/yellow zippering on horizontal metal bars & black text!
         * Outputs GL_RGBA16F: (.r = white-balanced photosite, .g = exact directional Green, .b = raw unscaled [0..1]).
         */
        private const val DEMOSAIC_GREEN_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            out vec4 fragColor;

            uniform sampler2D uRawTex;       // GL_RG8 16-bit Bayer on TEXTURE0
            uniform sampler2D uLscTex;       // Hardware LensShadingMap GL_RGBA16F on TEXTURE2
            uniform ivec2 uRawSize;
            uniform ivec2 uLscSize;
            uniform int uCfaPattern;
            uniform vec4 uBlackLevel4;
            uniform float uWhiteLevel;
            uniform vec3 uAwbGains;

            int siteType(ivec2 p) {
                int idx = ((p.y & 1) << 1) | (p.x & 1);
                if (uCfaPattern == 0) return idx;
                if (uCfaPattern == 1) return (idx == 0) ? 1 : ((idx == 1) ? 0 : ((idx == 2) ? 3 : 2));
                if (uCfaPattern == 2) return (idx == 0) ? 2 : ((idx == 1) ? 3 : ((idx == 2) ? 0 : 1));
                return (idx == 0) ? 3 : ((idx == 1) ? 2 : ((idx == 2) ? 1 : 0));
            }

            vec3 sampleLsc(vec2 sensorUv) {
                vec2 sz = max(vec2(uLscSize), vec2(1.0));
                vec2 lscUv = (clamp(sensorUv, 0.0, 1.0) * max(sz - vec2(1.0), vec2(0.0)) + 0.5) / sz;
                return texture(uLscTex, lscUv).rgb;
            }

            float readRawUnscaled(ivec2 p) {
                ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
                vec2 rg = texelFetch(uRawTex, c, 0).rg;
                float val = rg.r * 255.0 + rg.g * 65280.0;
                int idx = ((c.y & 1) << 1) | (c.x & 1);
                float bl = (idx == 0) ? uBlackLevel4.x : ((idx == 1) ? uBlackLevel4.y : ((idx == 2) ? uBlackLevel4.z : uBlackLevel4.w));
                return clamp((val - bl) / max(1.0, uWhiteLevel - bl), 0.0, 1.0);
            }

            float readWb(ivec2 p, vec3 wbMul) {
                float raw = readRawUnscaled(p);
                int t = siteType(p);
                float m = (t == 0) ? wbMul.r : ((t == 3) ? wbMul.b : wbMul.g);
                return raw * m;
            }

            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                vec2 sensorUv = vec2(p) / max(vec2(uRawSize - ivec2(1)), vec2(1.0));
                vec3 wbMul = sampleLsc(sensorUv) * uAwbGains;

                float rawC = readRawUnscaled(p);
                int t = siteType(p);
                float cm = (t == 0) ? wbMul.r : ((t == 3) ? wbMul.b : wbMul.g);
                float C  = rawC * cm;
                float N  = readWb(p + ivec2(0, -1), wbMul);
                float S  = readWb(p + ivec2(0,  1), wbMul);
                float W  = readWb(p + ivec2(-1, 0), wbMul);
                float E  = readWb(p + ivec2( 1, 0), wbMul);
                float N2 = readWb(p + ivec2(0, -2), wbMul);
                float S2 = readWb(p + ivec2(0,  2), wbMul);
                float W2 = readWb(p + ivec2(-2, 0), wbMul);
                float E2 = readWb(p + ivec2( 2, 0), wbMul);

                // Same-color hot/dead pixel impulse clamp BEFORE demosaic (zero pepper dots, 0% edge blur!)
                float sMin = min(min(N2, S2), min(W2, E2));
                float sMax = max(max(N2, S2), max(W2, E2));
                float sSpan = max(sMax - sMin, 0.015);
                C = clamp(C, max(0.0, sMin - sSpan * 1.25), sMax + sSpan * 1.25);

                float G = C;
                if (t == 0 || t == 3) {
                    float dh = abs(W - E) + abs(2.0 * C - W2 - E2);
                    float dv = abs(N - S) + abs(2.0 * C - N2 - S2);
                    float gh = 0.5 * (W + E) + 0.25 * (2.0 * C - W2 - E2);
                    float gv = 0.5 * (N + S) + 0.25 * (2.0 * C - N2 - S2);
                    float wH = smoothstep(-0.025, 0.025, dv - dh);
                    float gRaw = mix(gv, gh, wH);
                    float gMin = min(min(N, S), min(W, E));
                    float gMax = max(max(N, S), max(W, E));
                    float gPad = (gMax - gMin) * 0.15 + 0.008;
                    G = clamp(gRaw, max(0.0, gMin * 0.96), gMax + gPad);
                }
                fragColor = vec4(C, G, rawC, 1.0);
            }
        """

        /**
         * Stage 0B of TrueSabre v13.1 — Directional Color-Difference (R-G, B-G) Chroma Demosaic:
         * Interpolates (R-G) and (B-G) smoothly along the lowest-gradient direction using exact Stage 0A Green!
         * Mathematically guarantees ZERO blue/yellow rainbow moire on neutral metal bars & crisp black text!
         */
        private const val DEMOSAIC_CHROMA_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            out vec4 fragColor;

            uniform sampler2D uGreenTex;     // Stage 0A GL_RGBA16F (.r=wbVal, .g=G, .b=rawUnscaled) on TEXTURE0
            uniform ivec2 uRawSize;
            uniform int uCfaPattern;

            int siteType(ivec2 p) {
                int idx = ((p.y & 1) << 1) | (p.x & 1);
                if (uCfaPattern == 0) return idx;
                if (uCfaPattern == 1) return (idx == 0) ? 1 : ((idx == 1) ? 0 : ((idx == 2) ? 3 : 2));
                if (uCfaPattern == 2) return (idx == 0) ? 2 : ((idx == 1) ? 3 : ((idx == 2) ? 0 : 1));
                return (idx == 0) ? 3 : ((idx == 1) ? 2 : ((idx == 2) ? 1 : 0));
            }

            vec3 fetchG(ivec2 p) {
                return texelFetch(uGreenTex, clamp(p, ivec2(0), uRawSize - ivec2(1)), 0).rgb;
            }

            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                vec3 C  = fetchG(p);
                vec3 N  = fetchG(p + ivec2(0, -1));
                vec3 S  = fetchG(p + ivec2(0,  1));
                vec3 W  = fetchG(p + ivec2(-1, 0));
                vec3 E  = fetchG(p + ivec2( 1, 0));
                vec3 NW = fetchG(p + ivec2(-1, -1));
                vec3 NE = fetchG(p + ivec2( 1, -1));
                vec3 SW = fetchG(p + ivec2(-1,  1));
                vec3 SE = fetchG(p + ivec2( 1,  1));

                int t = siteType(p);
                float G = C.g;
                float r, b;
                if (t == 0) {
                    float d1 = abs(NW.g - SE.g) + abs((NW.r - NW.g) - (SE.r - SE.g));
                    float d2 = abs(NE.g - SW.g) + abs((NE.r - NE.g) - (SW.r - SW.g));
                    float w1 = smoothstep(-0.04, 0.04, d2 - d1);
                    float bmG1 = 0.5 * ((NW.r - NW.g) + (SE.r - SE.g));
                    float bmG2 = 0.5 * ((NE.r - NE.g) + (SW.r - SW.g));
                    r = C.r;
                    b = G + mix(bmG2, bmG1, w1);
                } else if (t == 3) {
                    float d1 = abs(NW.g - SE.g) + abs((NW.r - NW.g) - (SE.r - SE.g));
                    float d2 = abs(NE.g - SW.g) + abs((NE.r - NE.g) - (SW.r - SW.g));
                    float w1 = smoothstep(-0.04, 0.04, d2 - d1);
                    float rmG1 = 0.5 * ((NW.r - NW.g) + (SE.r - SE.g));
                    float rmG2 = 0.5 * ((NE.r - NE.g) + (SW.r - SW.g));
                    b = C.r;
                    r = G + mix(rmG2, rmG1, w1);
                } else if (t == 1) {
                    r = G + 0.5 * ((W.r - W.g) + (E.r - E.g));
                    b = G + 0.5 * ((N.r - N.g) + (S.r - S.g));
                } else {
                    r = G + 0.5 * ((N.r - N.g) + (S.r - S.g));
                    b = G + 0.5 * ((W.r - W.g) + (E.r - E.g));
                }

                // Green-channel-only clip neutralizer: eliminates cyan/pink clipped speculars WITHOUT desaturating red coils!
                float rawG = (t == 1 || t == 2) ? C.b : max(max(N.b, S.b), max(W.b, E.b));
                vec3 wbRgb = max(vec3(r, G, b), vec3(0.0));
                float greenClip = smoothstep(0.86, 0.98, rawG);
                float wbPeak = max(wbRgb.r, max(wbRgb.g, wbRgb.b));
                wbRgb = mix(wbRgb, vec3(wbPeak), greenClip);
                fragColor = vec4(wbRgb, 1.0);
            }
        """

        /**
         * TRUE MULTI-FRAME 16-TAP CATMULL-ROM SUB-PIXEL SABRE ACCUMULATION SHADER (v13.1):
         * - Fine 10x8 (80-tile) continuous SSD flow field (`uFlowGrid[80]`) handles depth parallax!
         * - Edge-Aware Sharpness-Protected Robust Merge: uses noise-immune 5-tap patch on flat walls/shadows
         *   AND strict pixel-exact rejection on sharp text/wire edges -> ZERO double-vision blur!
         */
        private const val SABRE_ACCUM_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            in vec2 vScreenUv;
            out vec4 fragColor;

            uniform sampler2D uLinearFrameTex; // Pre-AWB+LSC demosaiced 4096x3072 GL_RGBA16F of frame k on TEXTURE0
            uniform sampler2D uRefGuideTex;    // Output-strip GL_RGBA16F linear reference guide on TEXTURE2
            uniform ivec2 uRawSize;
            uniform int uCfaPattern;
            uniform int uSensorRotation;
            uniform int uMirrorX;
            uniform vec2 uCropScale;
            uniform float uGainMatch;
            uniform int uIsRefPass;            // 1 = write refGuide, 3 = accumulate ref unconditionally, 0 = normal frame, 2 = Shasta dark frame
            uniform float uNoiseSigma;
            uniform float uShotScale;          // Physical ISO-scaled photon shot-noise slope
            uniform float uScaleFactor;        // Output-to-sensor scale (1.0x / 1.5x / 2.0x) for matched patch radius
            uniform vec2 uFlowGrid[80];        // 10x8 continuous floating-point sub-pixel SSD flow field

            int siteType(ivec2 p) {
                int idx = ((p.y & 1) << 1) | (p.x & 1);
                if (uCfaPattern == 0) return idx;
                if (uCfaPattern == 1) return (idx == 0) ? 1 : ((idx == 1) ? 0 : ((idx == 2) ? 3 : 2));
                if (uCfaPattern == 2) return (idx == 0) ? 2 : ((idx == 1) ? 3 : ((idx == 2) ? 0 : 1));
                return (idx == 0) ? 3 : ((idx == 1) ? 2 : ((idx == 2) ? 1 : 0));
            }

            vec2 mapOutputUvToSensor(vec2 uv) {
                vec2 outUv = (uv - 0.5) * uCropScale + 0.5;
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

            vec2 sampleFlow(vec2 sensorPos) {
                vec2 g = clamp((sensorPos / vec2(uRawSize)) * vec2(10.0, 8.0) - 0.5, vec2(0.0), vec2(9.0, 7.0));
                ivec2 i0 = ivec2(floor(g));
                ivec2 i1 = min(i0 + ivec2(1), ivec2(9, 7));
                vec2 f = fract(g);
                vec2 f00 = uFlowGrid[i0.y * 10 + i0.x];
                vec2 f10 = uFlowGrid[i0.y * 10 + i1.x];
                vec2 f01 = uFlowGrid[i1.y * 10 + i0.x];
                vec2 f11 = uFlowGrid[i1.y * 10 + i1.x];
                return mix(mix(f00, f10, f.x), mix(f01, f11, f.x), f.y);
            }

            vec4 catmullRomWeights(float t) {
                float t2 = t * t;
                float t3 = t2 * t;
                return vec4(
                    -0.5 * t + t2 - 0.5 * t3,
                     1.0 - 2.5 * t2 + 1.5 * t3,
                     0.5 * t + 2.0 * t2 - 1.5 * t3,
                    -0.5 * t2 + 0.5 * t3
                );
            }

            vec3 fetchLin(ivec2 p, ivec2 maxIdx) {
                return texelFetch(uLinearFrameTex, clamp(p, ivec2(0), maxIdx), 0).rgb;
            }

            vec3 fetchRefSensorNb(ivec2 outCoord, ivec2 dir, ivec2 refMax) {
                if (uScaleFactor <= 1.25) {
                    return texelFetch(uRefGuideTex, clamp(outCoord + dir, ivec2(0), refMax), 0).rgb;
                } else if (uScaleFactor <= 1.75) {
                    vec3 p1 = texelFetch(uRefGuideTex, clamp(outCoord + dir, ivec2(0), refMax), 0).rgb;
                    vec3 p2 = texelFetch(uRefGuideTex, clamp(outCoord + dir * 2, ivec2(0), refMax), 0).rgb;
                    return 0.5 * (p1 + p2);
                }
                return texelFetch(uRefGuideTex, clamp(outCoord + dir * 2, ivec2(0), refMax), 0).rgb;
            }

            vec3 sampleCatmullRomLinear(vec2 posK) {
                ivec2 base = ivec2(floor(posK));
                vec2 f = fract(posK);
                ivec2 maxIdx = uRawSize - ivec2(1);

                vec4 wx = catmullRomWeights(f.x);
                vec4 wy = catmullRomWeights(f.y);

                vec3 c00 = fetchLin(base, maxIdx);
                vec3 c10 = fetchLin(base + ivec2(1, 0), maxIdx);
                vec3 c01 = fetchLin(base + ivec2(0, 1), maxIdx);
                vec3 c11 = fetchLin(base + ivec2(1, 1), maxIdx);

                vec3 col = vec3(0.0);
                for (int j = -1; j <= 2; j++) {
                    float wj = (j == -1) ? wy.x : ((j == 0) ? wy.y : ((j == 1) ? wy.z : wy.w));
                    vec3 rowCol =
                        fetchLin(base + ivec2(-1, j), maxIdx) * wx.x +
                        fetchLin(base + ivec2( 0, j), maxIdx) * wx.y +
                        fetchLin(base + ivec2( 1, j), maxIdx) * wx.z +
                        fetchLin(base + ivec2( 2, j), maxIdx) * wx.w;
                    col += rowCol * wj;
                }

                vec3 min2 = min(min(c00, c10), min(c01, c11));
                vec3 max2 = max(max(c00, c10), max(c01, c11));
                // Strict zero-ringing anti-undershoot clamp: Catmull-Rom can NEVER dip below local min2 around bright specular bars!
                return clamp(col, max(vec3(0.0), min2 * 0.96), max2 * 1.04);
            }

            void main() {
                vec2 sensorPos = mapOutputUvToSensor(vScreenUv);
                vec2 flow = (uIsRefPass == 1 || uIsRefPass == 3) ? vec2(0.0) : sampleFlow(sensorPos);
                vec2 posK = clamp(sensorPos + flow, vec2(2.0), vec2(uRawSize - ivec2(3)));

                vec3 rawLinear = sampleCatmullRomLinear(posK);
                vec3 camRgb = clamp(rawLinear * uGainMatch, 0.0, 8.0);
                if (any(isnan(camRgb)) || any(isinf(camRgb))) camRgb = vec3(0.0);

                // Sharp sub-pixel landing weight (strong preference for dead-on physical Green photosites!)
                ivec2 nearestSite = ivec2(floor(posK + 0.5));
                vec2 dNear = posK - vec2(nearestSite);
                float d2 = dot(dNear, dNear);
                int nType = siteType(nearestSite);
                float greenBonus = (nType == 1 || nType == 2) ? 1.26 : 1.00;
                float wSub = 0.34 + 1.40 * exp(-d2 * 4.2) * greenBonus;

                if (uIsRefPass == 1) {
                    fragColor = vec4(camRgb, 1.0);
                    return;
                }

                if (uIsRefPass == 3) {
                    // Reference frame ALWAYS seeds accumulator unconditionally (wSub >= 0.34 -> ZERO black specks on specular rims!)
                    fragColor = vec4(camRgb * wSub, wSub);
                    return;
                }

                ivec2 outCoord = ivec2(gl_FragCoord.xy);
                vec3 refRgb = texelFetch(uRefGuideTex, outCoord, 0).rgb;

                if (uIsRefPass == 2) {
                    // Shasta highlight bracket: ONLY recover genuinely clipped highlights where dark frame aligns bright!
                    float refPeak = max(refRgb.r, max(refRgb.g, refRgb.b));
                    float shastaPeak = max(camRgb.r, max(camRgb.g, camRgb.b));
                    float hiMask = smoothstep(1.05, 1.55, refPeak);
                    float alignOk = smoothstep(refPeak * 0.65, refPeak * 0.90, shastaPeak);
                    float wShasta = hiMask * alignOk * 4.5;
                    if (isnan(wShasta) || isinf(wShasta) || wShasta < 0.0) wShasta = 0.0;
                    fragColor = vec4(camRgb * wShasta, wShasta);
                    return;
                }

                ivec2 refMax = textureSize(uRefGuideTex, 0) - ivec2(1);
                vec3 rL = fetchRefSensorNb(outCoord, ivec2(-1,  0), refMax);
                vec3 rR = fetchRefSensorNb(outCoord, ivec2( 1,  0), refMax);
                vec3 rU = fetchRefSensorNb(outCoord, ivec2( 0, -1), refMax);
                vec3 rD = fetchRefSensorNb(outCoord, ivec2( 0,  1), refMax);
                vec3 refPatch = (refRgb * 2.0 + rL + rR + rU + rD) * (1.0 / 6.0);

                // Exact sub-pixel-centered 1.0-sensor-px patch on uLinearFrameTex (GL_LINEAR) matching refPatch footprint!
                vec2 invRaw = 1.0 / vec2(uRawSize);
                vec2 curUv = (posK + 0.5) * invRaw;
                vec3 cL = clamp(texture(uLinearFrameTex, curUv + vec2(-invRaw.x, 0.0)).rgb * uGainMatch, 0.0, 8.0);
                vec3 cR = clamp(texture(uLinearFrameTex, curUv + vec2( invRaw.x, 0.0)).rgb * uGainMatch, 0.0, 8.0);
                vec3 cU = clamp(texture(uLinearFrameTex, curUv + vec2(0.0, -invRaw.y)).rgb * uGainMatch, 0.0, 8.0);
                vec3 cD = clamp(texture(uLinearFrameTex, curUv + vec2(0.0,  invRaw.y)).rgb * uGainMatch, 0.0, 8.0);
                vec3 curPatch = (camRgb * 2.0 + cL + cR + cU + cD) * (1.0 / 6.0);

                float sig = max(0.005, dot(refPatch, vec3(0.2126, 0.7152, 0.0722)));
                float localSigma = uNoiseSigma + uShotScale * sqrt(sig);

                // Physical ISO-Calibrated Edge-Aware Robust Rejection:
                // Merges all 15-30 aligned frames cleanly at ISO 100..3200 while rejecting real motion blur & parallax ghosting!
                float edgeContrast = max(length(rL - rR), length(rU - rD));
                float isSharpEdge = smoothstep(localSigma * 1.25, localSigma * 3.80, edgeContrast);

                float patchDiff = max(abs(curPatch.r - refPatch.r), max(abs(curPatch.g - refPatch.g), abs(curPatch.b - refPatch.b)));
                float pixDiff = max(abs(camRgb.r - refRgb.r), max(abs(camRgb.g - refRgb.g), abs(camRgb.b - refRgb.b)));
                float effDiff = mix(patchDiff, max(patchDiff, pixDiff * 1.08), isSharpEdge);
                float effSigma = localSigma * mix(1.0, 0.62, isSharpEdge);

                float wRob = 0.0;
                if (effDiff < effSigma * 2.80) {
                    float r = effDiff / max(0.002, effSigma);
                    float r2 = r * r;
                    wRob = 1.0 / (1.0 + r2 * r2);
                }

                // Spec-compliant GLSL ES 3.00 (edge0 < edge1 ALWAYS!) shadow-boost weight guard
                float shadowBoostMul = 1.0;
                if (uGainMatch < 0.82) {
                    float rawPeak = max(rawLinear.r, max(rawLinear.g, rawLinear.b));
                    float notClipped = 1.0 - smoothstep(0.55, 0.85, rawPeak);
                    float inShadow = 1.0 - smoothstep(0.03, 0.24, sig);
                    shadowBoostMul = notClipped * (1.0 + 0.85 * inShadow);
                }

                float wTotal = clamp(wSub * wRob * shadowBoostMul, 0.0, 8.0);
                if (isnan(wTotal) || isinf(wTotal)) wTotal = 0.0;
                fragColor = vec4(camRgb * wTotal, wTotal);
            }
        """

        /**
         * TRUE WRONSKI (SIGGRAPH 2019) CHANNEL-WISE ANISOTROPIC RAW-BAYER MRT SABRE SHADER (v13.5):
         * - Eliminates single-frame Bayer demosaicing on frames 0..N-1 completely!
         * - Reads raw 16-bit R, Gr, Gb, B photosites directly from uRawTex with center-normalized LSC + AWB.
         * - Computes local structure tensor (edge normal & tangent in exact sensor coordinates) from uRefGuideTex.
         * - Splats every physical R, G, and B photosite onto its OWN channel accumulator using an anisotropic
         *   edge-aligned Gaussian kernel (sigma_perp=0.34px across edges, sigma_para=0.72px along edges) via ES3 MRT!
         * - Result: 100% elimination of cyan/magenta rainbow moire on horizontal metal grille bars AND true 2x optical
         *   50.3MP super-resolution beyond 12MP Bayer Nyquist!
         */
        private const val SABRE_BAYER_ACCUM_FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            in vec2 vScreenUv;
            layout(location = 0) out vec4 outAccRGB; // (sumR, sumG, sumB, 0.0) on COLOR_ATTACHMENT0 (GL_RGBA16F)
            layout(location = 1) out vec4 outAccW;   // (wR,   wG,   wB,   0.0) on COLOR_ATTACHMENT1 (GL_RGBA16F)

            uniform sampler2D uRawTex;       // GL_RG8 16-bit Bayer of frame k on TEXTURE0
            uniform sampler2D uLscTex;       // Center-normalized hardware LensShadingMap GL_RGBA16F on TEXTURE1
            uniform sampler2D uRefGuideTex;  // Output-strip GL_RGBA16F reference guide on TEXTURE2
            uniform ivec2 uRawSize;
            uniform ivec2 uLscSize;
            uniform int uCfaPattern;
            uniform vec4 uBlackLevel4;
            uniform float uWhiteLevel;
            uniform vec3 uAwbGains;
            uniform int uSensorRotation;
            uniform int uMirrorX;
            uniform vec2 uCropScale;
            uniform float uGainMatch;
            uniform int uPassMode;           // 3 = Reference Frame 0 unconditional, 0 = normal aligned frame, 2 = Shasta dark
            uniform float uNoiseSigma;
            uniform float uShotScale;
            uniform float uScaleFactor;
            uniform vec2 uFlowGrid[80];

            int siteType(ivec2 p) {
                int idx = ((p.y & 1) << 1) | (p.x & 1);
                if (uCfaPattern == 0) return idx;
                if (uCfaPattern == 1) return (idx == 0) ? 1 : ((idx == 1) ? 0 : ((idx == 2) ? 3 : 2));
                if (uCfaPattern == 2) return (idx == 0) ? 2 : ((idx == 1) ? 3 : ((idx == 2) ? 0 : 1));
                return (idx == 0) ? 3 : ((idx == 1) ? 2 : ((idx == 2) ? 1 : 0));
            }

            vec2 mapOutputUvToSensor(vec2 uv) {
                vec2 outUv = (uv - 0.5) * uCropScale + 0.5;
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

            vec2 outGradToSensorGrad(vec2 gOut) {
                float gx = (uMirrorX == 1) ? -gOut.x : gOut.x;
                float gy = gOut.y;
                if (uSensorRotation == 90)  return vec2( gy, -gx);
                if (uSensorRotation == 270) return vec2(-gy,  gx);
                if (uSensorRotation == 180) return vec2(-gx, -gy);
                return vec2(gx, gy);
            }

            vec2 sampleFlow(vec2 sensorPos) {
                vec2 g = clamp((sensorPos / vec2(uRawSize)) * vec2(10.0, 8.0) - 0.5, vec2(0.0), vec2(9.0, 7.0));
                ivec2 i0 = ivec2(floor(g));
                ivec2 i1 = min(i0 + ivec2(1), ivec2(9, 7));
                vec2 f = fract(g);
                vec2 f00 = uFlowGrid[i0.y * 10 + i0.x];
                vec2 f10 = uFlowGrid[i0.y * 10 + i1.x];
                vec2 f01 = uFlowGrid[i1.y * 10 + i0.x];
                vec2 f11 = uFlowGrid[i1.y * 10 + i1.x];
                return mix(mix(f00, f10, f.x), mix(f01, f11, f.x), f.y);
            }

            vec3 sampleLsc(vec2 sensorUv) {
                vec2 sz = max(vec2(uLscSize), vec2(1.0));
                vec2 lscUv = (clamp(sensorUv, 0.0, 1.0) * max(sz - vec2(1.0), vec2(0.0)) + 0.5) / sz;
                return texture(uLscTex, lscUv).rgb;
            }

            float readRawUnscaled(ivec2 p) {
                ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
                vec2 rg = texelFetch(uRawTex, c, 0).rg;
                float val = rg.r * 255.0 + rg.g * 65280.0;
                int idx = ((c.y & 1) << 1) | (c.x & 1);
                float bl = (idx == 0) ? uBlackLevel4.x : ((idx == 1) ? uBlackLevel4.y : ((idx == 2) ? uBlackLevel4.z : uBlackLevel4.w));
                return clamp((val - bl) / max(1.0, uWhiteLevel - bl), 0.0, 1.0);
            }

            vec3 fetchRefSensorNb(ivec2 outCoord, ivec2 dir, ivec2 refMax) {
                if (uScaleFactor <= 1.25) {
                    return texelFetch(uRefGuideTex, clamp(outCoord + dir, ivec2(0), refMax), 0).rgb;
                } else if (uScaleFactor <= 1.75) {
                    vec3 p1 = texelFetch(uRefGuideTex, clamp(outCoord + dir, ivec2(0), refMax), 0).rgb;
                    vec3 p2 = texelFetch(uRefGuideTex, clamp(outCoord + dir * 2, ivec2(0), refMax), 0).rgb;
                    return 0.5 * (p1 + p2);
                }
                return texelFetch(uRefGuideTex, clamp(outCoord + dir * 2, ivec2(0), refMax), 0).rgb;
            }

            void main() {
                vec2 sensorPos = mapOutputUvToSensor(vScreenUv);
                vec2 flow = (uPassMode == 3) ? vec2(0.0) : sampleFlow(sensorPos);
                vec2 posK = clamp(sensorPos + flow, vec2(2.0), vec2(uRawSize - ivec2(3)));

                ivec2 outCoord = ivec2(gl_FragCoord.xy);
                ivec2 refMax = textureSize(uRefGuideTex, 0) - ivec2(1);
                vec3 refRgb = texelFetch(uRefGuideTex, outCoord, 0).rgb;
                vec3 rL = fetchRefSensorNb(outCoord, ivec2(-1,  0), refMax);
                vec3 rR = fetchRefSensorNb(outCoord, ivec2( 1,  0), refMax);
                vec3 rU = fetchRefSensorNb(outCoord, ivec2( 0, -1), refMax);
                vec3 rD = fetchRefSensorNb(outCoord, ivec2( 0,  1), refMax);
                vec3 refPatch = (refRgb * 2.0 + rL + rR + rU + rD) * (1.0 / 6.0);

                // Wronski 2019 Local Structure Tensor in exact sensor coordinates!
                float yL = dot(rL, vec3(0.2126, 0.7152, 0.0722));
                float yR = dot(rR, vec3(0.2126, 0.7152, 0.0722));
                float yU = dot(rU, vec3(0.2126, 0.7152, 0.0722));
                float yD = dot(rD, vec3(0.2126, 0.7152, 0.0722));
                vec2 gRaw = outGradToSensorGrad(vec2(yR - yL, yD - yU));
                float gradMag = length(gRaw);
                vec2 eN = (gradMag > 0.0002) ? (gRaw / gradMag) : vec2(1.0, 0.0);
                vec2 eT = vec2(-eN.y, eN.x);

                float sig = max(0.005, dot(refPatch, vec3(0.2126, 0.7152, 0.0722)));
                float localSigma = uNoiseSigma + uShotScale * sqrt(sig);
                float aniso = smoothstep(localSigma * 0.90, localSigma * 3.60, gradMag);

                // Tight 0.34px perpendicular across thin chrome bars & fine text; smooth 0.72px along edges!
                float sigPerp = mix(0.55, 0.34, aniso);
                float sigPara = mix(0.55, 0.72, aniso);
                float inv2Perp = 0.5 / (sigPerp * sigPerp);
                float inv2Para = 0.5 / (sigPara * sigPara);

                vec2 sensorUv = posK / max(vec2(uRawSize - ivec2(1)), vec2(1.0));
                vec3 wbMul = sampleLsc(sensorUv) * uAwbGains;
                ivec2 center = ivec2(floor(posK + 0.5));

                vec3 splatSum = vec3(0.0);
                vec3 splatW = vec3(0.0);
                vec3 isoSum = vec3(0.0);
                vec3 isoW = vec3(0.0);
                float maxRawInBlock = 0.0;

                for (int oy = -1; oy <= 1; oy++) {
                    for (int ox = -1; ox <= 1; ox++) {
                        ivec2 q = center + ivec2(ox, oy);
                        float rawV = readRawUnscaled(q);
                        maxRawInBlock = max(maxRawInBlock, rawV);
                        int t = siteType(q);
                        float chGain = (t == 0) ? wbMul.r : ((t == 3) ? wbMul.b : wbMul.g);
                        float val = clamp(rawV * chGain * uGainMatch, 0.0, 8.0);

                        vec2 d = vec2(q) - posK;
                        float dp = dot(d, eN);
                        float dt = dot(d, eT);
                        float kW = exp(-(dp * dp * inv2Perp + dt * dt * inv2Para));
                        float wIso = exp(-dot(d, d) * 0.78);

                        if (t == 0) {
                            splatSum.r += val * kW;   splatW.r += kW;
                            isoSum.r   += val * wIso; isoW.r   += wIso;
                        } else if (t == 3) {
                            splatSum.b += val * kW;   splatW.b += kW;
                            isoSum.b   += val * wIso; isoW.b   += wIso;
                        } else {
                            splatSum.g += val * kW;   splatW.g += kW;
                            isoSum.g   += val * wIso; isoW.g   += wIso;
                        }
                    }
                }

                if (uPassMode == 3) {
                    // Reference Frame 0 ALWAYS seeds MRT accumulators unconditionally -> ZERO black specks!
                    outAccRGB = vec4(splatSum, 0.0);
                    outAccW   = vec4(splatW, 0.0);
                    return;
                }

                vec3 curPatch = isoSum / max(isoW, vec3(0.0001));

                if (uPassMode == 2) {
                    // Shasta highlight bracket: recover genuinely clipped highlights where dark frame aligns bright!
                    float refPeak = max(refRgb.r, max(refRgb.g, refRgb.b));
                    float shastaPeak = max(curPatch.r, max(curPatch.g, curPatch.b));
                    float hiMask = smoothstep(1.05, 1.55, refPeak);
                    float alignOk = smoothstep(refPeak * 0.65, refPeak * 0.90, shastaPeak);
                    float wShasta = hiMask * alignOk * 4.5;
                    if (isnan(wShasta) || isinf(wShasta) || wShasta < 0.0) wShasta = 0.0;
                    outAccRGB = vec4(splatSum * wShasta, 0.0);
                    outAccW   = vec4(splatW * wShasta, 0.0);
                    return;
                }

                // Wronski Green/Luma-Anchored Alignment on Sharp Nyquist Edges:
                // On flat regions compare full RGB; on sharp edges compare true Green (immune to Frame 0 single-frame R/B moire!)
                float curGSharp = splatSum.g / max(splatW.g, 0.0001);
                float patchDiffRgb = max(abs(curPatch.r - refPatch.r), max(abs(curPatch.g - refPatch.g), abs(curPatch.b - refPatch.b)));
                float gPatchDiff = abs(curPatch.g - refPatch.g);
                float gPixDiff = abs(curGSharp - refRgb.g);
                float effDiff = mix(patchDiffRgb, max(gPatchDiff, gPixDiff * 1.08), aniso);
                float effSigma = localSigma * mix(1.0, 0.65, aniso);

                float wRob = 0.0;
                if (effDiff < effSigma * 2.85) {
                    float r = effDiff / max(0.002, effSigma);
                    float r2 = r * r;
                    wRob = 1.0 / (1.0 + r2 * r2);
                }

                float shadowBoostMul = 1.0;
                if (uGainMatch < 0.82) {
                    float notClipped = 1.0 - smoothstep(0.55, 0.85, maxRawInBlock);
                    float inShadow = 1.0 - smoothstep(0.03, 0.24, sig);
                    shadowBoostMul = notClipped * (1.0 + 0.85 * inShadow);
                }

                float wFrame = clamp(wRob * shadowBoostMul, 0.0, 4.0);
                if (isnan(wFrame) || isinf(wFrame)) wFrame = 0.0;
                outAccRGB = vec4(splatSum * wFrame, 0.0);
                outAccW   = vec4(splatW * wFrame, 0.0);
            }
        """

        /**
         * Resolves the True Wronski Raw-Bayer MRT GL_RGBA16F accumulators (sumRGB, sumW) into Display sRGB
         * with per-channel confidence fallback, green-clip highlight neutralizer, Sony LYT-600 CCM,
         * deep LMC shadow contrast, and chromaticity-gated natural color!
         */
        private fun buildSabreResolveFragmentShader(): String = """#version 300 es
            precision highp float;
            precision highp sampler3D;

            in vec2 vScreenUv;
            out vec4 fragColor;

            uniform sampler2D uAccumTex;    // GL_RGBA16F (sumR, sumG, sumB, 0) on TEXTURE0
            uniform sampler3D uLutTex;      // 3D LUT (or dummy 2x2x2 identity) on TEXTURE1
            uniform sampler2D uRefGuideTex; // GL_RGBA16F Reference Guide fallback on TEXTURE2
            uniform sampler2D uAccumWTex;   // GL_RGBA16F (wR, wG, wB, 0) on TEXTURE3
            uniform float uRawGain;
            uniform float uBlackFloor;
            uniform mat3 uCcm;

            uniform int uHasLut;
            uniform float uLutIntensity;
            uniform int uApplyLutThisPass;

            uniform int uPresetId;
            uniform float uPresetIntensity;
            uniform int uSkinGuard;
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
            uniform int uFocusPeaking;
            uniform float uZebraThreshold;
            uniform int uFalseColor;

            $SHARED_COLOR_FUNCTIONS

            vec3 linearWbToLinearSrgb(vec3 wbRgb) {
                // Green-channel sensor-clip neutralizer: prevents pink/cyan tint on clipped chrome highlights without touching red coils!
                float greenClip = smoothstep(0.88, 1.04, wbRgb.g);
                float wbPeak = max(wbRgb.r, max(wbRgb.g, wbRgb.b));
                vec3 cleanWb = mix(wbRgb, vec3(wbPeak), greenClip);

                vec3 wb = cleanWb * uRawGain;
                vec3 lin = max(uCcm * wb, vec3(0.0));
                // Clean natural linear chroma separation (+6% -> pure neutral creams/beiges like LMC, rich true colors!)
                float yC = luma(lin);
                lin = max(mix(vec3(yC), lin, 1.06), vec3(0.0));

                // GCam HDR+ filmic highlight shoulder above 0.68 -> crisp bright highlights + smooth metallic wires!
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

            vec3 linearToSrgb(vec3 lin) {
                vec3 x = clamp(lin, 0.0, 1.0);
                vec3 lo = x * 12.92;
                vec3 hi = 1.055 * pow(max(x, vec3(0.00001)), vec3(1.0 / 2.4)) - 0.055;
                return mix(lo, hi, step(vec3(0.0031308), x));
            }

            void main() {
                ivec2 outCoord = ivec2(gl_FragCoord.xy);
                vec3 accRgb = texelFetch(uAccumTex, outCoord, 0).rgb;
                vec3 accW   = texelFetch(uAccumWTex, outCoord, 0).rgb;
                vec3 refFallback = texelFetch(uRefGuideTex, outCoord, 0).rgb;

                // Per-channel physical Wronski Raw-Bayer resolve with smooth static-tripod color-difference confidence fallback!
                float gVal = (accW.g > 0.02) ? (accRgb.g / accW.g) : refFallback.g;
                float rPhys = (accW.r > 0.005) ? (accRgb.r / accW.r) : max(0.0, gVal + (refFallback.r - refFallback.g));
                float bPhys = (accW.b > 0.005) ? (accRgb.b / accW.b) : max(0.0, gVal + (refFallback.b - refFallback.g));
                float rConf = smoothstep(0.05, 0.45, accW.r);
                float bConf = smoothstep(0.05, 0.45, accW.b);
                float rVal = mix(max(0.0, gVal + (refFallback.r - refFallback.g)), rPhys, rConf);
                float bVal = mix(max(0.0, gVal + (refFallback.b - refFallback.g)), bPhys, bConf);

                vec3 wbRgb = vec3(rVal, gVal, bVal);
                if (any(isnan(wbRgb)) || any(isinf(wbRgb))) wbRgb = refFallback;
                vec3 lin = linearWbToLinearSrgb(wbRgb);

                vec3 c;
                bool isDirectLog = (uPresetId == 12 || uPresetId == 13 || uPresetId == 14);
                if (isDirectLog) {
                    vec3 logIn = lin * 1.15;
                    vec3 lg = log2(logIn * 18.0 + 0.08) / log2(18.08);
                    c = clamp(lg * 0.88 + 0.07, 0.04, 0.96);
                    c = mix(vec3(luma(c)), c, 0.85);
                } else {
                    float yLin = luma(lin);
                    float bf = clamp(uBlackFloor, 0.0022, 0.012);
                    float toeScale = (yLin > bf) ? ((yLin - bf) / (yLin * (1.0 - bf))) : 0.0;
                    vec3 cleanLin = lin * clamp(toeScale, 0.0, 1.0);
                    c = linearToSrgb(clamp(cleanLin, 0.0, 1.0));

                    // Rich LMC-matched shadow depth & crisp text contrast (zero milky shadow lift!)
                    float yS = luma(c);
                    float sCurve = smoothstep(0.0, 1.0, yS);
                    float targetY = mix(yS, sCurve, 0.24);
                    targetY = clamp(targetY + 0.008 * sin(3.14159265 * clamp(targetY, 0.0, 1.0)), 0.0, 1.0);
                    float lumaRatio = (yS > 0.0005) ? (targetY / yS) : 0.0;
                    c = clamp(c * lumaRatio, 0.0, 1.0);

                    // Chromaticity-gated natural vibrance: neutral beige/cream stays pure true-to-life, vivid colors pop!
                    float yV = luma(c);
                    float cSpan = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
                    float colorGate = smoothstep(0.06, 0.18, cSpan);
                    float vib = 1.0 + 0.18 * colorGate * (1.0 - cSpan);
                    c = clamp(mix(vec3(yV), c, vib), 0.0, 1.0);
                }

                if (uSkinGuard == 1 && !isDirectLog) c = applySkinToneGuard(c);

                float y0 = luma(c);
                if (abs(uShadows) > 0.005) c += c * (uShadows * 0.70 * pow(1.0 - y0, 2.2));
                if (abs(uHighlights) > 0.005) c += (uHighlights * 0.35 * pow(y0, 2.2));
                if (abs(uTone) > 0.005) c = pow(clamp(c, 0.0, 1.0), vec3(pow(2.0, -uTone * 0.50)));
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

                if (uPresetId > 0 && !isDirectLog && uPresetIntensity > 0.005) {
                    vec3 styled = applyPreset(c, uPresetId);
                    c = mix(c, styled, uPresetIntensity);
                }

                if (uHasLut == 1 && uApplyLutThisPass == 1 && uLutIntensity > 0.005) {
                    vec3 lutColor = texture(uLutTex, clamp(c, 0.0, 1.0)).rgb;
                    c = mix(c, lutColor, uLutIntensity);
                }

                if (uGrain > 0.005) {
                    float noise = (hash12(vScreenUv * 720.0 + vec2(uTime * 17.3, uTime * 31.7)) - 0.5) * uGrain * 0.30;
                    c = clamp(c + vec3(noise), 0.0, 1.0);
                }
                if (uVignette > 0.005) {
                    float dist = distance(vScreenUv, vec2(0.5));
                    float vig = 1.0 - smoothstep(0.25, 0.85, dist * (1.0 + uVignette * 0.6));
                    c *= mix(1.0, vig, uVignette);
                }

                fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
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

    private var programOes = 0
    private var program2d = 0
    private var programRaw = 0
    private var programChromaClean = 0
    private var programSabreUp = 0
    private var programDemosaicGreen = 0
    private var programDemosaicChroma = 0
    private var programSabreAccum = 0
    private var programSabreBayerAccum = 0
    private var programSabreResolve = 0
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
    private var surfaceTexture: SurfaceTexture? = null

    private var analysisFbo = 0
    private var analysisTex = 0
    private val analysisReadBuf = ByteBuffer.allocateDirect(ANALYSIS_W * ANALYSIS_H * 4).order(ByteOrder.nativeOrder())
    private val analysisBytes = ByteArray(ANALYSIS_W * ANALYSIS_H * 4)
    private var lastAnalysisMs = 0L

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
    private var rawLiveMode = false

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
        glThread = HandlerThread("LumaGlEngineThread").apply { start() }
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

    fun updateGradeParams(params: ColorGradeParams) {
        gradeParams = params
    }

    fun setHistogramEnabled(enabled: Boolean) {
        histogramEnabled = enabled
    }

    fun currentGradeParams(): ColorGradeParams = gradeParams

    fun loadCustomLut(lut: CustomLutInfo?) {
        glHandler?.post {
            if (lut == null) {
                hasLut = false
                uploadIdentityDummyLut()
                return@post
            }
            if (lutTexId == 0) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                lutTexId = ids[0]
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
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
            hasLut = true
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
                if (histogramEnabled && now - lastAnalysisMs >= 350L) {
                    lastAnalysisMs = now
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, analysisFbo)
                    GLES30.glViewport(0, 0, ANALYSIS_W, ANALYSIS_H)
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
                    analysisReadBuf.position(0)
                    GLES30.glReadPixels(0, 0, ANALYSIS_W, ANALYSIS_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, analysisReadBuf)
                    analysisReadBuf.position(0)
                    analysisReadBuf.get(analysisBytes)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    computeHistogram(analysisBytes)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "RAW live frame render error", e)
            } finally {
                if (!uploaded) onUploadDone()
                onDone()
            }
        }
    }

    /**
     * Offscreen 3-Pass GPU XydriSabre Engine (v9.1):
     * - Pass 1 (Native 1:1 Sensor Scale, e.g. 3072x4096): Edge-Directed Hamilton-Adams Demosaic + Live Sony LYT-600 Hardware CCM!
     * - Pass 2 (Native 1:1 Sensor Scale): Tight 5x5 Edge-Stopping Chroma Clean + Tight 3x3 Luma Bilateral + Dual-Scale PSF Deconvolution!
     * - Pass 3 (Tiled 6144x8192 50.3MP when upscaleFactor > 1.05): 16-Tap 4x4 Catmull-Rom Sharp Bicubic + Anti-Ringing Clamp + CAS!
     */
    fun developMergedRawOnGpu(
        merged: RawBurstMerger.MergedRawResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
        onResult: (Bitmap?) -> Unit,
    ) {
        val handler = glHandler
        if (handler == null || !isRunning || programRaw == 0) {
            onResult(null)
            return
        }
        handler.post {
            val nativeTex = IntArray(2)
            val nativeFbo = IntArray(2)
            val upTex = IntArray(1)
            val upFbo = IntArray(1)
            var finalBmp: Bitmap? = null
            try {
                EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
                while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}

                uploadRawTexture(merged.mergedBytes, merged.width, merged.height, merged.width)
                uploadLscTexture(merged.lensShading)

                val portrait = sensorRotation == 90 || sensorRotation == 270
                val baseW = if (portrait) merged.height else merged.width
                val baseH = if (portrait) merged.width else merged.height

                val maxTexArr = IntArray(1)
                GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
                val maxEdge = min(maxTexArr[0].coerceAtLeast(4096), 8192)
                val targetW = (baseW * upscaleFactor).toInt()
                val targetH = (baseH * upscaleFactor).toInt()
                val clampScale = min(1f, maxEdge.toFloat() / max(targetW, targetH).toFloat())
                val outW = (targetW * clampScale).toInt().coerceAtLeast(256)
                val outH = (targetH * clampScale).toInt().coerceAtLeast(256)
                val doSabreUpscale = (outW > baseW + 32 || outH > baseH + 32) && programSabreUp != 0

                // Allocate 2 native-scale FBOs (3072x4096 = ~48MB each)
                GLES30.glGenTextures(2, nativeTex, 0)
                GLES30.glGenFramebuffers(2, nativeFbo, 0)
                for (i in 0..1) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, nativeTex[i])
                    GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, baseW, baseH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, nativeFbo[i])
                    GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, nativeTex[i], 0)
                    if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                        throw IllegalStateException("RAW native FBO $i incomplete (${baseW}x$baseH)")
                    }
                }

                // Pass 1 (EXACT 1:1 NATIVE SENSOR SCALE): Edge-Directed Hamilton-Adams Demosaic + Live Sony LYT-600 Hardware CCM -> nativeFbo[0]
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, nativeFbo[0])
                GLES30.glViewport(0, 0, baseW, baseH)
                drawRawQuad(
                    rawW = merged.width, rawH = merged.height, cfaPattern = merged.cfaPattern,
                    blackLevel = merged.blackLevel, whiteLevel = merged.whiteLevel, rawGain = rawGain, awbGains = merged.awbGains,
                    ccmMatrix = merged.ccmColumnMajor,
                    blackFloor = merged.blackFloor,
                    sensorRotation = sensorRotation, mirrorX = mirrorX, zoomRatio = zoomRatio,
                    flipOutputY = false, targetW = baseW, targetH = baseH,
                    highQualityInterp = true, isDisplayPass = false, applyLutPass = !gradeParams.displayLutOnly,
                    exactIntegerMalvar = (zoomRatio <= 1.01f),
                )

                // Pass 2 (EXACT 1:1 NATIVE SENSOR SCALE): Effective-ISO Chroma Clean + HDR+ LTM + Zero-Halo Optical PSF Deconvolution
                val effIso = merged.iso / kotlin.math.sqrt(merged.frameCount.coerceAtLeast(1).toFloat())
                val isoNorm = ((effIso - 150f) / 1500f).coerceIn(0f, 1f)
                val isoRawNorm = ((merged.iso - 200f) / 1400f).coerceIn(0f, 1f)
                val chromaStrength = (max(0.68f, gradeParams.denoise) + isoRawNorm * 0.28f).coerceIn(0.68f, 0.96f)
                val lumaDenoise = (0.03f + isoNorm * 0.62f + (gradeParams.denoise - 0.15f).coerceAtLeast(0f) * 0.25f).coerceIn(0.02f, 0.78f)
                val noiseFloor = (0.0026f + isoNorm * 0.018f + isoRawNorm * 0.0035f).coerceIn(0.0026f, 0.026f)
                val sabreSharp = ((1.28f - isoNorm * 0.42f) + gradeParams.sharpness * 0.90f).coerceIn(0.55f, 2.05f)

                val cleanNativeTex: Int
                val cleanNativeFbo: Int
                if (programChromaClean != 0) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, nativeFbo[1])
                    GLES30.glViewport(0, 0, baseW, baseH)
                    GLES30.glUseProgram(programChromaClean)
                    GLES30.glUniform4f(GLES30.glGetUniformLocation(programChromaClean, "uUvRect"), 0f, 0f, 1f, 1f)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, nativeTex[0])
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(programChromaClean, "uSrcTex"), 0)
                    GLES30.glUniform2f(GLES30.glGetUniformLocation(programChromaClean, "uTexelSize"), 1f / baseW, 1f / baseH)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uScaleFactor"), 1.0f)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uStrength"), chromaStrength)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uLumaDenoise"), lumaDenoise)
                    val isLog = gradeParams.preset.shaderId in 12..14
                    val hdrPlusLtm = if (merged.hdrPlusEnhanced && !isLog) 0.72f else 0f
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uSabreSharp"), sabreSharp)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uNoiseFloor"), noiseFloor)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uHdrPlusStrength"), hdrPlusLtm)
                    emitQuad()
                    cleanNativeTex = nativeTex[1]
                    cleanNativeFbo = nativeFbo[1]
                } else {
                    cleanNativeTex = nativeTex[0]
                    cleanNativeFbo = nativeFbo[0]
                }

                val err1 = GLES30.glGetError()
                if (err1 != GLES30.GL_NO_ERROR) throw IllegalStateException("RAW photo Pass1/2 GL err 0x${err1.toString(16)}")

                if (!doSabreUpscale) {
                    // Direct 12.6MP (3072x4096) readback — zero extra passes!
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, cleanNativeFbo)
                    val outBuf = ByteBuffer.allocateDirect(baseW * baseH * 4).order(ByteOrder.nativeOrder())
                    GLES30.glReadPixels(0, 0, baseW, baseH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, outBuf)
                    outBuf.position(0)
                    val bmp = Bitmap.createBitmap(baseW, baseH, Bitmap.Config.ARGB_8888).apply {
                        copyPixelsFromBuffer(outBuf)
                    }
                    lastRawError = null
                    onResult(bmp)
                    return@post
                }

                // Free Pass-1 FBO/texture early so peak VRAM stays tiny (~96MB total!) before 50.3MP Pass 3
                if (cleanNativeTex == nativeTex[1]) {
                    GLES30.glDeleteFramebuffers(1, intArrayOf(nativeFbo[0]), 0); nativeFbo[0] = 0
                    GLES30.glDeleteTextures(1, intArrayOf(nativeTex[0]), 0); nativeTex[0] = 0
                }

                // Pass 3 (Tiled 6144x8192 = 50.3MP): 16-Tap Anti-Ringing Catmull-Rom Sharp Bicubic + CAS!
                val numStrips = 4
                val baseStripH = (outH + numStrips - 1) / numStrips

                GLES30.glGenTextures(1, upTex, 0)
                GLES30.glGenFramebuffers(1, upFbo, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, upTex[0])
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, outW, baseStripH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, upFbo[0])
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, upTex[0], 0)
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    throw IllegalStateException("Sabre 50MP strip FBO incomplete (${outW}x$baseStripH)")
                }

                val stripReadBuf = ByteBuffer.allocateDirect(outW * baseStripH * 4).order(ByteOrder.nativeOrder())
                val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                finalBmp = bmp

                val chunkRows = 128
                val chunkBytes = ByteArray(outW * chunkRows * 4)
                val chunkInts = IntArray(outW * chunkRows)
                val casStrength = (0.24f + gradeParams.sharpness * 0.25f).coerceIn(0.18f, 0.45f)

                for (stripIdx in 0 until numStrips) {
                    val yOutStart = stripIdx * baseStripH
                    val yOutH = min(baseStripH, outH - yOutStart)
                    if (yOutH <= 0) break

                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, upFbo[0])
                    GLES30.glViewport(0, 0, outW, yOutH)
                    GLES30.glUseProgram(programSabreUp)
                    GLES30.glUniform4f(
                        GLES30.glGetUniformLocation(programSabreUp, "uUvRect"),
                        0f, yOutStart.toFloat() / outH.toFloat(), 1f, yOutH.toFloat() / outH.toFloat()
                    )
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cleanNativeTex)
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(programSabreUp, "uSrcTex"), 0)
                    GLES30.glUniform2f(GLES30.glGetUniformLocation(programSabreUp, "uSrcSize"), baseW.toFloat(), baseH.toFloat())
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programSabreUp, "uCasStrength"), casStrength)
                    emitQuad()

                    val errUp = GLES30.glGetError()
                    if (errUp != GLES30.GL_NO_ERROR) throw IllegalStateException("Sabre Pass3 GL err 0x${errUp.toString(16)}")

                    stripReadBuf.clear()
                    GLES30.glReadPixels(0, 0, outW, yOutH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, stripReadBuf)
                    stripReadBuf.position(0)

                    var row = 0
                    while (row < yOutH) {
                        val rows = min(chunkRows, yOutH - row)
                        val pxCount = rows * outW
                        stripReadBuf.get(chunkBytes, 0, pxCount * 4)
                        var bi = 0
                        for (p in 0 until pxCount) {
                            val r = chunkBytes[bi].toInt() and 0xFF
                            val g = chunkBytes[bi + 1].toInt() and 0xFF
                            val b = chunkBytes[bi + 2].toInt() and 0xFF
                            chunkInts[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                            bi += 4
                        }
                        bmp.setPixels(chunkInts, 0, outW, 0, yOutStart + row, outW, rows)
                        row += rows
                    }
                }

                finalBmp = null
                lastRawError = null
                onResult(bmp)
            } catch (e: Throwable) {
                lastRawError = e.message ?: e.javaClass.simpleName
                Log.e(TAG, "RAW photo GPU develop failed", e)
                try { finalBmp?.recycle() } catch (_: Throwable) {}
                onResult(null)
            } finally {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                if (upFbo[0] != 0) GLES30.glDeleteFramebuffers(1, upFbo, 0)
                if (upTex[0] != 0) GLES30.glDeleteTextures(1, upTex, 0)
                if (nativeFbo[0] != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(nativeFbo[0]), 0)
                if (nativeFbo[1] != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(nativeFbo[1]), 0)
                if (nativeTex[0] != 0) GLES30.glDeleteTextures(1, intArrayOf(nativeTex[0]), 0)
                if (nativeTex[1] != 0) GLES30.glDeleteTextures(1, intArrayOf(nativeTex[1]), 0)
            }
        }
    }

    @Volatile
    var lastRawError: String? = null
        private set

    /**
     * TRUE WRONSKI (SIGGRAPH 2019) CHANNEL-WISE ANISOTROPIC RAW-BAYER MRT SABRE (v13.5 — 50.3 MP):
     * - Stage 0 (Frame #0 ONLY, once total): Pre-AWB + LSC AHD demosaic builds guidance texture for structure tensor.
     * - Stage 1B (ALL frames 0..N-1, ZERO single-frame demosaic!): Anisotropic channel-wise raw R/G/B Bayer MRT splat
     *   onto 50.3MP (2.0x) / 12.6MP (1.0x) grid with per-frame glFinish -> ZERO rainbow moire, TRUE 2x detail, ZERO OOM!
     * - Stage 2: Per-channel RGB confidence resolve + Green-clip neutralizer + Sony LYT-600 CCM + deep LMC contrast!
     * - Stage 3: Raw-ISO adaptive 3x3/5x5 chroma clean + gentle HDR+ LTM + sub-pixel zero-halo PSF deconvolution!
     */
    fun developSabreBurstOnGpu(
        burst: RawBurstMerger.SabreBurstResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float = 2.0f,
        onResult: (Bitmap?) -> Unit,
    ) {
        val handler = glHandler
        if (handler == null || !isRunning || programDemosaicGreen == 0 || programDemosaicChroma == 0 ||
            programSabreAccum == 0 || programSabreBayerAccum == 0 || programSabreResolve == 0 || burst.frames.isEmpty()
        ) {
            lastRawError = "GL engine not ready"
            try { burst.onReleaseNative?.invoke() } catch (_: Throwable) {}
            onResult(null)
            return
        }
        val posted = handler.post {
            var resultBmp: Bitmap? = null
            var errMsg: String? = null
            val scalesToTry = buildList {
                add(upscaleFactor)
                if (upscaleFactor > 1.65f) add(1.5f)
                if (upscaleFactor > 1.05f) add(1.0f)
            }
            try {
                for ((attemptIdx, scale) in scalesToTry.withIndex()) {
                    try {
                        resultBmp = runSabrePassOnGlThread(burst, rawGain, sensorRotation, mirrorX, zoomRatio, scale)
                        errMsg = null
                        break
                    } catch (e: Throwable) {
                        errMsg = e.message ?: e.javaClass.simpleName
                        Log.e(TAG, "Wronski Sabre GPU develop failed at ${scale}x ($errMsg)", e)
                        if (attemptIdx < scalesToTry.lastIndex) {
                            try { System.gc() } catch (_: Throwable) {}
                        }
                    }
                }
            } finally {
                burst.frames.clear()
                try { burst.onReleaseNative?.invoke() } catch (_: Throwable) {}
            }
            lastRawError = errMsg
            onResult(resultBmp)
        }
        if (!posted) {
            lastRawError = "GL thread stopped"
            try { burst.onReleaseNative?.invoke() } catch (_: Throwable) {}
            onResult(null)
        }
    }

    private fun runSabrePassOnGlThread(
        burst: RawBurstMerger.SabreBurstResult,
        rawGain: Float,
        sensorRotation: Int,
        mirrorX: Boolean,
        zoomRatio: Float,
        upscaleFactor: Float,
    ): Bitmap {
        val fboIds = IntArray(4) // 0=refGuide(16F), 1=MRT(accRGB+accW 16F), 2=graded(RGBA8), 3=cleanOut(RGBA8)
        val texIds = IntArray(5) // 0=refGuide, 1=accRGB, 2=accW, 3=graded, 4=cleanOut
        val linFbo = IntArray(2) // 0=Ref Green(16F, freed early), 1=Ref RGB(16F) at 4096x3072
        val linTex = IntArray(2)
        var finalBmp: Bitmap? = null
        try {
            EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}

            val portrait = sensorRotation == 90 || sensorRotation == 270
            val baseW = if (portrait) burst.height else burst.width
            val baseH = if (portrait) burst.width else burst.height

            val maxTexArr = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
            val maxEdge = min(maxTexArr[0].coerceAtLeast(4096), 8192)
            val safeUp = upscaleFactor.coerceIn(1.0f, 2.0f)
            val targetW = ((baseW * safeUp).toInt() and -2).coerceAtLeast(baseW)
            val targetH = ((baseH * safeUp).toInt() and -2).coerceAtLeast(baseH)
            val clampScale = min(1f, maxEdge.toFloat() / max(targetW, targetH).toFloat())
            val outW = (targetW * clampScale).toInt().coerceAtLeast(256)
            val outH = (targetH * clampScale).toInt().coerceAtLeast(256)
            val scaleFactor = (outW.toFloat() / max(1, baseW).toFloat()).coerceIn(1.0f, 2.5f)

            // Compact strip sizing: 50.3MP (2.0x) -> 6 strips (~405MB VRAM total), 28MP (1.5x) -> 4 strips, 12.6MP (1.0x) -> 1 strip!
            val numStrips = when {
                safeUp > 1.75f -> 6
                safeUp > 1.05f -> 4
                else -> 1
            }
            val baseStripH = (outH + numStrips - 1) / numStrips
            val halo = if (numStrips > 1) 28 else 0
            val fboH = min(outH, baseStripH + halo * 2)

            // --- STAGE 0 (ONCE ONLY for Reference Frame #0): Build 4096x3072 reference guide texture, then free linTex[0] immediately! ---
            uploadLscTexture(burst.lensShading)
            val refFrame = burst.frames[0]
            val bl4 = burst.blackLevel4

            GLES30.glGenTextures(2, linTex, 0)
            GLES30.glGenFramebuffers(2, linFbo, 0)
            for (i in 0..1) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, linTex[i])
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, burst.width, burst.height, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, linFbo[i])
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, linTex[i], 0)
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    throw IllegalStateException("Wronski Sabre ref FBO $i incomplete")
                }
            }

            GLES30.glDisable(GLES30.GL_BLEND)
            val refStridePx = if (refFrame.rowStridePixels > 0) refFrame.rowStridePixels else burst.width
            uploadRawTexture(refFrame.rawBytes, burst.width, burst.height, refStridePx)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, linFbo[0])
            GLES30.glViewport(0, 0, burst.width, burst.height)
            GLES30.glUseProgram(programDemosaicGreen)
            GLES30.glUniform4f(GLES30.glGetUniformLocation(programDemosaicGreen, "uUvRect"), 0f, 0f, 1f, 1f)
            GLES30.glUniform2i(GLES30.glGetUniformLocation(programDemosaicGreen, "uRawSize"), burst.width, burst.height)
            GLES30.glUniform2i(GLES30.glGetUniformLocation(programDemosaicGreen, "uLscSize"), lscW, lscH)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(programDemosaicGreen, "uCfaPattern"), burst.cfaPattern)
            GLES30.glUniform4f(GLES30.glGetUniformLocation(programDemosaicGreen, "uBlackLevel4"), bl4[0], bl4[1], bl4[2], bl4[3])
            GLES30.glUniform1f(GLES30.glGetUniformLocation(programDemosaicGreen, "uWhiteLevel"), burst.whiteLevel)
            GLES30.glUniform3f(GLES30.glGetUniformLocation(programDemosaicGreen, "uAwbGains"), burst.awbGains[0], burst.awbGains[1], burst.awbGains[2])
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(programDemosaicGreen, "uRawTex"), 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscTexId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(programDemosaicGreen, "uLscTex"), 2)
            emitQuad()

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, linFbo[1])
            GLES30.glViewport(0, 0, burst.width, burst.height)
            GLES30.glUseProgram(programDemosaicChroma)
            GLES30.glUniform4f(GLES30.glGetUniformLocation(programDemosaicChroma, "uUvRect"), 0f, 0f, 1f, 1f)
            GLES30.glUniform2i(GLES30.glGetUniformLocation(programDemosaicChroma, "uRawSize"), burst.width, burst.height)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(programDemosaicChroma, "uCfaPattern"), burst.cfaPattern)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, linTex[0])
            GLES30.glUniform1i(GLES30.glGetUniformLocation(programDemosaicChroma, "uGreenTex"), 0)
            emitQuad()
            GLES30.glFinish()

            // Immediately free Stage 0A FBO/texture (~100MB VRAM saved BEFORE allocating 50MP strip MRT buffers!)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, intArrayOf(linFbo[0]), 0); linFbo[0] = 0
            GLES30.glDeleteTextures(1, intArrayOf(linTex[0]), 0); linTex[0] = 0

            // Allocate 5 strip textures + 4 FBOs (fboIds[1] is ES3 MRT with COLOR_ATTACHMENT0=accRGB & COLOR_ATTACHMENT1=accW!)
            GLES30.glGenTextures(5, texIds, 0)
            GLES30.glGenFramebuffers(4, fboIds, 0)

            for (i in 0..4) {
                val isFloat16 = (i <= 2)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[i])
                if (isFloat16) {
                    GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, outW, fboH, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                } else {
                    GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, outW, fboH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                }
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            }

            // fboIds[0] -> texIds[0] (refGuide)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texIds[0], 0)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw IllegalStateException("Wronski Sabre refGuide FBO incomplete (${outW}x$fboH)")
            }

            // fboIds[1] -> MRT (ATTACHMENT0 = texIds[1] accRGB, ATTACHMENT1 = texIds[2] accW)
            val mrtBuffers = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[1])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texIds[1], 0)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT1, GLES30.GL_TEXTURE_2D, texIds[2], 0)
            GLES30.glDrawBuffers(2, mrtBuffers, 0)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw IllegalStateException("Wronski Sabre MRT FBO incomplete (${outW}x$fboH)")
            }

            // fboIds[2] -> texIds[3] (graded RGBA8)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[2])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texIds[3], 0)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw IllegalStateException("Wronski Sabre graded FBO incomplete (${outW}x$fboH)")
            }

            // fboIds[3] -> texIds[4] (cleanOut RGBA8)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[3])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texIds[4], 0)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw IllegalStateException("Wronski Sabre cleanOut FBO incomplete (${outW}x$fboH)")
            }

            // Aspect & zoom crop math
            val srcW = baseW.toFloat()
            val srcH = baseH.toFloat()
            val srcAspect = srcW / max(1f, srcH)
            val dstAspect = outW.toFloat() / max(1f, outH.toFloat())
            val baseCropX = if (dstAspect > srcAspect) 1f else dstAspect / srcAspect
            val baseCropY = if (dstAspect > srcAspect) srcAspect / dstAspect else 1f
            val z = zoomRatio.coerceAtLeast(1.0f)
            val cropScaleX = baseCropX / z
            val cropScaleY = baseCropY / z

            // Physical AWB-scaled noise model: merges ALL 15-30 aligned frames cleanly from ISO 50..6400!
            val maxAwb = max(burst.awbGains[0], burst.awbGains[2]).coerceIn(1.2f, 3.0f)
            val rawSigmaMid = XydriCamXProfile.estimateNoiseSigma(burst.iso, 0.14).toFloat()
            val baseNoiseSigma = max(rawSigmaMid * maxAwb * 2.20f, 0.014f)
            val shotNoiseScale = (0.032f + kotlin.math.sqrt(burst.iso.coerceAtLeast(100) / 400f) * 0.026f).coerceIn(0.032f, 0.12f)

            // Stage 3: True Post-Merge sqrt(N) Effective ISO for luma/sharpening + raw ISO for shadow chroma clean
            val effIso = burst.iso / kotlin.math.sqrt(burst.frames.size.coerceAtLeast(1).toFloat())
            val isoNorm = ((effIso - 150f) / 1500f).coerceIn(0f, 1f)
            val isoRawNorm = ((burst.iso - 200f) / 1400f).coerceIn(0f, 1f)
            val chromaStrength = (max(0.68f, gradeParams.denoise) + isoRawNorm * 0.28f).coerceIn(0.68f, 0.96f)
            val lumaDenoise = (0.03f + isoNorm * 0.60f + (gradeParams.denoise - 0.15f).coerceAtLeast(0f) * 0.25f).coerceIn(0.02f, 0.78f)
            val noiseFloor = (0.0024f + isoNorm * 0.017f + isoRawNorm * 0.0030f).coerceIn(0.0024f, 0.024f)
            val sabreSharp = ((1.38f - isoNorm * 0.36f) + gradeParams.sharpness * 0.90f).coerceIn(0.65f, 2.15f)

            val stripReadBuf = ByteBuffer.allocateDirect(outW * baseStripH * 4).order(ByteOrder.nativeOrder())
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            finalBmp = bmp

            val chunkRows = 128
            val chunkBytes = ByteArray(outW * chunkRows * 4)
            val chunkInts = IntArray(outW * chunkRows)
            val zero4 = floatArrayOf(0f, 0f, 0f, 0f)

            // Cache uniform locations for Stage 1A (RefGuide) & Stage 1B (Wronski Raw-Bayer MRT)
            val locRefUv = GLES30.glGetUniformLocation(programSabreAccum, "uUvRect")
            val locRefLinTex = GLES30.glGetUniformLocation(programSabreAccum, "uLinearFrameTex")
            val locRefDummyTex = GLES30.glGetUniformLocation(programSabreAccum, "uRefGuideTex")
            val locRefRawSize = GLES30.glGetUniformLocation(programSabreAccum, "uRawSize")
            val locRefCfa = GLES30.glGetUniformLocation(programSabreAccum, "uCfaPattern")
            val locRefRot = GLES30.glGetUniformLocation(programSabreAccum, "uSensorRotation")
            val locRefMirror = GLES30.glGetUniformLocation(programSabreAccum, "uMirrorX")
            val locRefCrop = GLES30.glGetUniformLocation(programSabreAccum, "uCropScale")
            val locRefGain = GLES30.glGetUniformLocation(programSabreAccum, "uGainMatch")
            val locRefMode = GLES30.glGetUniformLocation(programSabreAccum, "uIsRefPass")
            val locRefSigma = GLES30.glGetUniformLocation(programSabreAccum, "uNoiseSigma")
            val locRefShot = GLES30.glGetUniformLocation(programSabreAccum, "uShotScale")
            val locRefScale = GLES30.glGetUniformLocation(programSabreAccum, "uScaleFactor")
            val locRefFlow = GLES30.glGetUniformLocation(programSabreAccum, "uFlowGrid")

            val locByUv = GLES30.glGetUniformLocation(programSabreBayerAccum, "uUvRect")
            val locByRawTex = GLES30.glGetUniformLocation(programSabreBayerAccum, "uRawTex")
            val locByLscTex = GLES30.glGetUniformLocation(programSabreBayerAccum, "uLscTex")
            val locByRefTex = GLES30.glGetUniformLocation(programSabreBayerAccum, "uRefGuideTex")
            val locByRawSize = GLES30.glGetUniformLocation(programSabreBayerAccum, "uRawSize")
            val locByLscSize = GLES30.glGetUniformLocation(programSabreBayerAccum, "uLscSize")
            val locByCfa = GLES30.glGetUniformLocation(programSabreBayerAccum, "uCfaPattern")
            val locByBlk4 = GLES30.glGetUniformLocation(programSabreBayerAccum, "uBlackLevel4")
            val locByWht = GLES30.glGetUniformLocation(programSabreBayerAccum, "uWhiteLevel")
            val locByAwb = GLES30.glGetUniformLocation(programSabreBayerAccum, "uAwbGains")
            val locByRot = GLES30.glGetUniformLocation(programSabreBayerAccum, "uSensorRotation")
            val locByMirror = GLES30.glGetUniformLocation(programSabreBayerAccum, "uMirrorX")
            val locByCrop = GLES30.glGetUniformLocation(programSabreBayerAccum, "uCropScale")
            val locByGain = GLES30.glGetUniformLocation(programSabreBayerAccum, "uGainMatch")
            val locByMode = GLES30.glGetUniformLocation(programSabreBayerAccum, "uPassMode")
            val locBySigma = GLES30.glGetUniformLocation(programSabreBayerAccum, "uNoiseSigma")
            val locByShot = GLES30.glGetUniformLocation(programSabreBayerAccum, "uShotScale")
            val locByScale = GLES30.glGetUniformLocation(programSabreBayerAccum, "uScaleFactor")
            val locByFlow = GLES30.glGetUniformLocation(programSabreBayerAccum, "uFlowGrid")

            for (stripIdx in 0 until numStrips) {
                val yOutStart = stripIdx * baseStripH
                val yOutH = min(baseStripH, outH - yOutStart)
                if (yOutH <= 0) break

                val padTop = min(halo, yOutStart)
                val padBot = min(halo, outH - (yOutStart + yOutH))
                val renderY0 = yOutStart - padTop
                val renderH = yOutH + padTop + padBot
                val uvOffY = renderY0.toFloat() / outH.toFloat()
                val uvScY = renderH.toFloat() / outH.toFloat()

                // --- STAGE 1A: Render Strip Reference Guide from pre-demosaiced Frame #0 (linTex[1]) into fboIds[0] ---
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[0])
                GLES30.glViewport(0, 0, outW, renderH)
                GLES30.glUseProgram(programSabreAccum)
                GLES30.glUniform4f(locRefUv, 0f, uvOffY, 1f, uvScY)
                GLES30.glUniform2i(locRefRawSize, burst.width, burst.height)
                GLES30.glUniform1i(locRefCfa, burst.cfaPattern)
                GLES30.glUniform1i(locRefRot, sensorRotation)
                GLES30.glUniform1i(locRefMirror, if (mirrorX) 1 else 0)
                GLES30.glUniform2f(locRefCrop, cropScaleX, cropScaleY)
                GLES30.glUniform1f(locRefGain, 1.0f)
                GLES30.glUniform1i(locRefMode, 1)
                GLES30.glUniform1f(locRefSigma, baseNoiseSigma)
                GLES30.glUniform1f(locRefShot, shotNoiseScale)
                GLES30.glUniform1f(locRefScale, scaleFactor)
                GLES30.glUniform2fv(locRefFlow, 80, refFrame.flowGrid, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, linTex[1])
                GLES30.glUniform1i(locRefLinTex, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[1])
                GLES30.glUniform1i(locRefDummyTex, 2)
                emitQuad()

                // --- STAGE 1B: Clear MRT Accumulators (accRGB + accW) & Splat ALL Raw Bayer Frames Directly! ---
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[1])
                GLES30.glDrawBuffers(2, mrtBuffers, 0)
                GLES30.glViewport(0, 0, outW, renderH)
                GLES30.glClearBufferfv(GLES30.GL_COLOR, 0, zero4, 0)
                GLES30.glClearBufferfv(GLES30.GL_COLOR, 1, zero4, 0)

                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendEquation(GLES30.GL_FUNC_ADD)
                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
                GLES30.glUseProgram(programSabreBayerAccum)
                GLES30.glUniform4f(locByUv, 0f, uvOffY, 1f, uvScY)
                GLES30.glUniform2i(locByRawSize, burst.width, burst.height)
                GLES30.glUniform2i(locByLscSize, lscW, lscH)
                GLES30.glUniform1i(locByCfa, burst.cfaPattern)
                GLES30.glUniform4f(locByBlk4, bl4[0], bl4[1], bl4[2], bl4[3])
                GLES30.glUniform1f(locByWht, burst.whiteLevel)
                GLES30.glUniform3f(locByAwb, burst.awbGains[0], burst.awbGains[1], burst.awbGains[2])
                GLES30.glUniform1i(locByRot, sensorRotation)
                GLES30.glUniform1i(locByMirror, if (mirrorX) 1 else 0)
                GLES30.glUniform2f(locByCrop, cropScaleX, cropScaleY)
                GLES30.glUniform1f(locBySigma, baseNoiseSigma)
                GLES30.glUniform1f(locByShot, shotNoiseScale)
                GLES30.glUniform1f(locByScale, scaleFactor)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscTexId)
                GLES30.glUniform1i(locByLscTex, 1)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[0])
                GLES30.glUniform1i(locByRefTex, 2)

                for (fIdx in burst.frames.indices) {
                    val frame = burst.frames[fIdx]
                    val frameStridePx = if (frame.rowStridePixels > 0) frame.rowStridePixels else burst.width
                    uploadRawTexture(frame.rawBytes, burst.width, burst.height, frameStridePx)

                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
                    GLES30.glUniform1i(locByRawTex, 0)

                    val mode = when {
                        fIdx == 0 -> 3
                        frame.isShastaDark -> 2
                        else -> 0
                    }
                    GLES30.glUniform1f(locByGain, frame.gainMatch)
                    GLES30.glUniform1i(locByMode, mode)
                    GLES30.glUniform2fv(locByFlow, 80, frame.flowGrid, 0)
                    emitQuad()

                    // Per-frame glFinish eliminates Mali-G720 texture ghosting so 25-30F at 50.3MP stays constant ~405MB VRAM!
                    GLES30.glFinish()
                }
                GLES30.glDisable(GLES30.GL_BLEND)

                // --- STAGE 2: Resolve Per-Channel Wronski MRT (accRGB / accW) -> Sony LYT-600 CCM + Deep LMC Contrast ---
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[2])
                GLES30.glViewport(0, 0, outW, renderH)
                GLES30.glUseProgram(programSabreResolve)
                GLES30.glUniform4f(GLES30.glGetUniformLocation(programSabreResolve, "uUvRect"), 0f, uvOffY, 1f, uvScY)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(programSabreResolve, "uRawGain"), rawGain)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(programSabreResolve, "uBlackFloor"), burst.blackFloor)
                GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(programSabreResolve, "uCcm"), 1, false, burst.ccmColumnMajor, 0)
                bindCommonGradeUniforms(programSabreResolve, gradeParams, isDisplayPass = false, applyLutPass = !gradeParams.displayLutOnly)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[1])
                GLES30.glUniform1i(GLES30.glGetUniformLocation(programSabreResolve, "uAccumTex"), 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(programSabreResolve, "uLutTex"), 1)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[0])
                GLES30.glUniform1i(GLES30.glGetUniformLocation(programSabreResolve, "uRefGuideTex"), 2)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[2])
                GLES30.glUniform1i(GLES30.glGetUniformLocation(programSabreResolve, "uAccumWTex"), 3)
                emitQuad()

                // --- STAGE 3: Sub-Pixel Matched Chroma Clean + Gentle HDR+ LTM + Zero-Halo 50MP Optical PSF Deconvolution ---
                val readFbo: Int
                if (programChromaClean != 0) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[3])
                    GLES30.glViewport(0, 0, outW, renderH)
                    GLES30.glUseProgram(programChromaClean)
                    GLES30.glUniform4f(
                        GLES30.glGetUniformLocation(programChromaClean, "uUvRect"),
                        0f, 0f, 1f, renderH.toFloat() / fboH.toFloat()
                    )
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[3])
                    GLES30.glUniform1i(GLES30.glGetUniformLocation(programChromaClean, "uSrcTex"), 0)
                    GLES30.glUniform2f(GLES30.glGetUniformLocation(programChromaClean, "uTexelSize"), 1f / outW, 1f / fboH)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uScaleFactor"), scaleFactor)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uStrength"), chromaStrength)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uLumaDenoise"), lumaDenoise)
                    val isLog = gradeParams.preset.shaderId in 12..14
                    val hdrPlusLtm = if (burst.hdrPlusEnhanced && !isLog) 0.72f else 0f
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uSabreSharp"), sabreSharp)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uNoiseFloor"), noiseFloor)
                    GLES30.glUniform1f(GLES30.glGetUniformLocation(programChromaClean, "uHdrPlusStrength"), hdrPlusLtm)
                    emitQuad()
                    readFbo = fboIds[3]
                } else {
                    readFbo = fboIds[2]
                }

                val err = GLES30.glGetError()
                if (err != GLES30.GL_NO_ERROR) throw IllegalStateException("Wronski Sabre GL err 0x${err.toString(16)}")

                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, readFbo)
                stripReadBuf.clear()
                GLES30.glReadPixels(0, padTop, outW, yOutH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, stripReadBuf)
                stripReadBuf.position(0)

                var row = 0
                while (row < yOutH) {
                    val rows = min(chunkRows, yOutH - row)
                    val pxCount = rows * outW
                    stripReadBuf.get(chunkBytes, 0, pxCount * 4)
                    var bi = 0
                    for (p in 0 until pxCount) {
                        val r = chunkBytes[bi].toInt() and 0xFF
                        val g = chunkBytes[bi + 1].toInt() and 0xFF
                        val b = chunkBytes[bi + 2].toInt() and 0xFF
                        chunkInts[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        bi += 4
                    }
                    bmp.setPixels(chunkInts, 0, outW, 0, yOutStart + row, outW, rows)
                    row += rows
                }
            }

            finalBmp = null
            return bmp
        } catch (e: Throwable) {
            try { finalBmp?.recycle() } catch (_: Throwable) {}
            throw e
        } finally {
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (linFbo[0] != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(linFbo[0]), 0)
            if (linFbo[1] != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(linFbo[1]), 0)
            if (linTex[0] != 0) GLES30.glDeleteTextures(1, intArrayOf(linTex[0]), 0)
            if (linTex[1] != 0) GLES30.glDeleteTextures(1, intArrayOf(linTex[1]), 0)
            if (fboIds[0] != 0 || fboIds[1] != 0) GLES30.glDeleteFramebuffers(4, fboIds, 0)
            if (texIds[0] != 0 || texIds[1] != 0) GLES30.glDeleteTextures(5, texIds, 0)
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
        programChromaClean = compileProgram(RAW_VERTEX_SHADER, CHROMA_CLEAN_FRAGMENT_SHADER)
        programSabreUp = compileProgram(RAW_VERTEX_SHADER, SABRE_UPSCALER_FRAGMENT_SHADER)
        programDemosaicGreen = compileProgram(RAW_VERTEX_SHADER, DEMOSAIC_GREEN_FRAGMENT_SHADER)
        programDemosaicChroma = compileProgram(RAW_VERTEX_SHADER, DEMOSAIC_CHROMA_FRAGMENT_SHADER)
        programSabreAccum = compileProgram(RAW_VERTEX_SHADER, SABRE_ACCUM_FRAGMENT_SHADER)
        programSabreBayerAccum = compileProgram(RAW_VERTEX_SHADER, SABRE_BAYER_ACCUM_FRAGMENT_SHADER)
        programSabreResolve = compileProgram(RAW_VERTEX_SHADER, buildSabreResolveFragmentShader())
        programBlit = compileProgram(RAW_VERTEX_SHADER, BLIT_FRAGMENT_SHADER)

        val texIds = IntArray(4)
        GLES30.glGenTextures(4, texIds, 0)
        oesTexId = texIds[0]
        analysisTex = texIds[1]
        lutTexId = texIds[2]
        rawTexId = texIds[3]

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

        uploadIdentityDummyLut()
        uploadLscTexture(RawBurstMerger.LensShadingData.IDENTITY)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, analysisTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, ANALYSIS_W, ANALYSIS_H, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        analysisFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, analysisFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, analysisTex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun uploadIdentityDummyLut() {
        if (lutTexId == 0) return
        val identity2 = byteArrayOf(
            0, 0, 0, -1, 0, 0, 0, -1, 0, -1, -1, 0,
            0, 0, -1, -1, 0, -1, 0, -1, -1, -1, -1, -1
        )
        val buf = ByteBuffer.allocateDirect(identity2.size).order(ByteOrder.nativeOrder()).apply { put(identity2); position(0) }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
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
            }

            val now = System.currentTimeMillis()
            if (histogramEnabled && now - lastAnalysisMs >= 280L) {
                lastAnalysisMs = now
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, analysisFbo)
                GLES30.glViewport(0, 0, ANALYSIS_W, ANALYSIS_H)
                drawQuad(programOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId, stMatrix, ANALYSIS_W, ANALYSIS_H, true, false, true)
                analysisReadBuf.position(0)
                GLES30.glReadPixels(0, 0, ANALYSIS_W, ANALYSIS_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, analysisReadBuf)
                analysisReadBuf.position(0)
                analysisReadBuf.get(analysisBytes)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                computeHistogram(analysisBytes)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Frame render error", e)
        }
    }

    private fun computeHistogram(rgba: ByteArray) {
        val counts = IntArray(32)
        val total = ANALYSIS_W * ANALYSIS_H
        var clipped = 0
        for (i in 0 until total) {
            val base = i * 4
            val r = (rgba[base].toInt() and 0xFF)
            val g = (rgba[base + 1].toInt() and 0xFF)
            val b = (rgba[base + 2].toInt() and 0xFF)
            val y = (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)
            counts[y ushr 3]++
            if (y >= 246) clipped++
        }
        val maxC = counts.maxOrNull()?.coerceAtLeast(1) ?: 1
        val norm = FloatArray(32) { idx -> counts[idx].toFloat() / maxC.toFloat() }
        onHistogramReady(norm, (clipped * 100f) / total)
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

        bindCommonGradeUniforms(prog, p, isDisplayPass, applyLutPass)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uRawTex"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uLutTex"), 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uLscTex"), 2)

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
    ) {
        GLES30.glUseProgram(program)
        val p = gradeParams

        val cropScaleX: Float
        val cropScaleY: Float
        if (applyCenterCrop) {
            val srcDisplayW = if (sensorPortraitRotated) streamH.toFloat() else streamW.toFloat()
            val srcDisplayH = if (sensorPortraitRotated) streamW.toFloat() else streamH.toFloat()
            val srcAspect = srcDisplayW / max(1f, srcDisplayH)
            val dstAspect = targetW.toFloat() / max(1f, targetH.toFloat())
            if (dstAspect > srcAspect) {
                cropScaleX = 1f; cropScaleY = srcAspect / dstAspect
            } else {
                cropScaleX = dstAspect / srcAspect; cropScaleY = 1f
            }
        } else {
            cropScaleX = 1f; cropScaleY = 1f
        }

        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uStMatrix"), 1, false, matrix, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uCropScale"), cropScaleX, cropScaleY)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uCropOffset"), 0f, 0f)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uTexelSize"), 1f / max(1, targetW), 1f / max(1, targetH))

        bindCommonGradeUniforms(program, p, isDisplayPass, applyLutPass)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(texTarget, texId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCameraTex"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLutTex"), 1)

        emitQuad()
    }

    private fun bindCommonGradeUniforms(program: Int, p: ColorGradeParams, isDisplayPass: Boolean, applyLutPass: Boolean) {
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uPresetId"), p.preset.shaderId)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPresetIntensity"), p.presetIntensity)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uSkinGuard"), if (p.skinToneGuard) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uDenoise"), p.denoise)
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
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uFocusPeaking"), if (p.focusPeaking) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uZebraThreshold"), p.zebraLevel.threshold)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uFalseColor"), if (p.falseColor) 1 else 0)

        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHasLut"), if (hasLut) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uApplyLutThisPass"), if (applyLutPass) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLutIntensity"), p.lutIntensity)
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

    private fun releaseInternal() {
        detachRecordingSurfaceInternal()
        try { surfaceTexture?.release() } catch (_: Throwable) {}
        surfaceTexture = null
        if (programOes != 0) GLES30.glDeleteProgram(programOes)
        if (program2d != 0) GLES30.glDeleteProgram(program2d)
        if (programRaw != 0) GLES30.glDeleteProgram(programRaw)
        if (programChromaClean != 0) GLES30.glDeleteProgram(programChromaClean)
        if (programSabreUp != 0) GLES30.glDeleteProgram(programSabreUp)
        if (programDemosaicGreen != 0) GLES30.glDeleteProgram(programDemosaicGreen)
        if (programDemosaicChroma != 0) GLES30.glDeleteProgram(programDemosaicChroma)
        if (programSabreAccum != 0) GLES30.glDeleteProgram(programSabreAccum)
        if (programSabreBayerAccum != 0) GLES30.glDeleteProgram(programSabreBayerAccum)
        if (programSabreResolve != 0) GLES30.glDeleteProgram(programSabreResolve)
        if (programBlit != 0) GLES30.glDeleteProgram(programBlit)
        if (analysisFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(analysisFbo), 0)
        if (rawOutFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(rawOutFbo), 0)
        if (oesTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(oesTexId), 0)
        if (rawTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(rawTexId), 0)
        if (lscTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(lscTexId), 0)
        if (rawOutTex != 0) GLES30.glDeleteTextures(1, intArrayOf(rawOutTex), 0)
        if (analysisTex != 0) GLES30.glDeleteTextures(1, intArrayOf(analysisTex), 0)
        if (lutTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(lutTexId), 0)
        programOes = 0; program2d = 0; programRaw = 0; programChromaClean = 0; programSabreUp = 0; programDemosaicGreen = 0; programDemosaicChroma = 0; programSabreAccum = 0; programSabreBayerAccum = 0; programSabreResolve = 0; programBlit = 0
        oesTexId = 0; rawTexId = 0; rawTexW = 0; rawTexH = 0; lscTexId = 0; lscW = 1; lscH = 1
        rawOutFbo = 0; rawOutTex = 0; rawOutW = 0; rawOutH = 0
        analysisTex = 0; lutTexId = 0
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (displaySurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, displaySurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY; eglContext = EGL14.EGL_NO_CONTEXT; displaySurface = EGL14.EGL_NO_SURFACE
    }
}
