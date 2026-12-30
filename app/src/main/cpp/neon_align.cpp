#include "neon_align.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define LUMAPRO_USE_NEON 1
#else
#define LUMAPRO_USE_NEON 0
#endif

namespace lumapro {

namespace {

inline int greenParityForCfa(int cfaPattern) {
    // RGGB(0) & BGGR(3): G sits where (x ^ y) & 1 == 1
    // GRBG(1) & GBRG(2): G sits where (x ^ y) & 1 == 0
    return (cfaPattern == 0 || cfaPattern == 3) ? 1 : 0;
}

// Compute NEON-accelerated SSD between two 2D float patches of size (patchW x patchH).
inline float patchSsdNeon(
    const float* refImg, int refW, int rx0, int ry0,
    const float* curImg, int curW, int cx0, int cy0,
    int patchW, int patchH, int stepY) {
    float total = 0.0f;
#if LUMAPRO_USE_NEON
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (int y = 0; y < patchH; y += stepY) {
        const float* rRow = refImg + (ry0 + y) * refW + rx0;
        const float* cRow = curImg + (cy0 + y) * curW + cx0;
        int x = 0;
        for (; x + 4 <= patchW; x += 4) {
            float32x4_t rv = vld1q_f32(rRow + x);
            float32x4_t cv = vld1q_f32(cRow + x);
            float32x4_t diff = vsubq_f32(rv, cv);
            acc = vfmaq_f32(acc, diff, diff);
        }
        for (; x < patchW; ++x) {
            float d = rRow[x] - cRow[x];
            total += d * d;
        }
    }
    total += vaddvq_f32(acc);
#else
    for (int y = 0; y < patchH; y += stepY) {
        const float* rRow = refImg + (ry0 + y) * refW + rx0;
        const float* cRow = curImg + (cy0 + y) * curW + cx0;
        for (int x = 0; x < patchW; ++x) {
            float d = rRow[x] - cRow[x];
            total += d * d;
        }
    }
#endif
    return total;
}

inline void downsample2x2Neon(
    const float* src, int srcW, int srcH,
    float* dst, int dstW, int dstH) {
    for (int y = 0; y < dstH; ++y) {
        const float* r0 = src + (2 * y) * srcW;
        const float* r1 = src + (2 * y + 1) * srcW;
        float* out = dst + y * dstW;
        int x = 0;
#if LUMAPRO_USE_NEON
        const float32x4_t q25 = vdupq_n_f32(0.25f);
        for (; x + 4 <= dstW; x += 4) {
            float32x4x2_t p0 = vld2q_f32(r0 + 2 * x);
            float32x4x2_t p1 = vld2q_f32(r1 + 2 * x);
            float32x4_t sum0 = vaddq_f32(p0.val[0], p0.val[1]);
            float32x4_t sum1 = vaddq_f32(p1.val[0], p1.val[1]);
            float32x4_t avg = vmulq_f32(vaddq_f32(sum0, sum1), q25);
            vst1q_f32(out + x, avg);
        }
#endif
        for (; x < dstW; ++x) {
            int sx = 2 * x;
            out[x] = 0.25f * (r0[sx] + r0[sx + 1] + r1[sx] + r1[sx + 1]);
        }
    }
}

inline float sampleBilinear(const float* img, int w, int h, float fx, float fy) {
    fx = std::clamp(fx, 0.0f, static_cast<float>(w - 2));
    fy = std::clamp(fy, 0.0f, static_cast<float>(h - 2));
    int x0 = static_cast<int>(fx);
    int y0 = static_cast<int>(fy);
    float tx = fx - static_cast<float>(x0);
    float ty = fy - static_cast<float>(y0);
    const float* r0 = img + y0 * w + x0;
    const float* r1 = r0 + w;
    float top = r0[0] + (r0[1] - r0[0]) * tx;
    float bot = r1[0] + (r1[1] - r1[0]) * tx;
    return top + (bot - top) * ty;
}

inline float sampleLscGreen(int cols, int rows, const float* rgba, float uNorm, float vNorm) {
    if (!rgba || cols <= 1 || rows <= 1) {
        return rgba ? rgba[1] : 1.0f;
    }
    float fx = std::clamp(uNorm, 0.0f, 1.0f) * static_cast<float>(cols - 1);
    float fy = std::clamp(vNorm, 0.0f, 1.0f) * static_cast<float>(rows - 1);
    int x0 = std::clamp(static_cast<int>(fx), 0, cols - 1);
    int y0 = std::clamp(static_cast<int>(fy), 0, rows - 1);
    int x1 = std::min(x0 + 1, cols - 1);
    int y1 = std::min(y0 + 1, rows - 1);
    float tx = fx - static_cast<float>(x0);
    float ty = fy - static_cast<float>(y0);
    float g00 = rgba[(y0 * cols + x0) * 4 + 1];
    float g10 = rgba[(y0 * cols + x1) * 4 + 1];
    float g01 = rgba[(y1 * cols + x0) * 4 + 1];
    float g11 = rgba[(y1 * cols + x1) * 4 + 1];
    float top = g00 + (g10 - g00) * tx;
    float bot = g01 + (g11 - g01) * tx;
    return top + (bot - top) * ty;
}

} // namespace

double measureGreenSharpnessNeon(
    const uint16_t* raw,
    int width,
    int height,
    int rowStridePixels,
    int cfaPattern) {
    if (!raw || width < 64 || height < 64 || rowStridePixels < width) {
        return 0.0;
    }
    const int greenParity = greenParityForCfa(cfaPattern);
    const int x0 = (width / 4) & ~1;
    const int x1 = ((width * 3) / 4) & ~1;
    const int y0 = (height / 4) & ~1;
    const int y1 = ((height * 3) / 4) & ~1;

    uint64_t energy = 0;
    uint64_t count = 0;

    for (int y = y0 + 2; y < y1 - 2; y += 8) {
        const uint16_t* rowC = raw + static_cast<size_t>(y) * rowStridePixels;
        const uint16_t* rowU = raw + static_cast<size_t>(y - 2) * rowStridePixels;
        const uint16_t* rowD = raw + static_cast<size_t>(y + 2) * rowStridePixels;
        const int gxOff = ((y & 1) == greenParity) ? 0 : 1;

        int x = x0 + 2 + gxOff;
#if LUMAPRO_USE_NEON
        // Process 4 green samples per step (stride 8 pixels = 32 pixels wide window)
        for (; x + 24 < x1 - 2; x += 32) {
            int32_t c0 = rowC[x],      l0 = rowC[x - 2],      r0 = rowC[x + 2],      u0 = rowU[x],      d0 = rowD[x];
            int32_t c1 = rowC[x + 8],  l1 = rowC[x + 6],      r1 = rowC[x + 10],     u1 = rowU[x + 8],  d1 = rowD[x + 8];
            int32_t c2 = rowC[x + 16], l2 = rowC[x + 14],     r2 = rowC[x + 18],     u2 = rowU[x + 16], d2 = rowD[x + 16];
            int32_t c3 = rowC[x + 24], l3 = rowC[x + 22],     r3 = rowC[x + 26],     u3 = rowU[x + 24], d3 = rowD[x + 24];

            int32x4_t vc = {c0, c1, c2, c3};
            int32x4_t vl = {l0, l1, l2, l3};
            int32x4_t vr = {r0, r1, r2, r3};
            int32x4_t vu = {u0, u1, u2, u3};
            int32x4_t vd = {d0, d1, d2, d3};

            int32x4_t lap = vsubq_s32(vshlq_n_s32(vc, 2), vaddq_s32(vaddq_s32(vl, vr), vaddq_s32(vu, vd)));
            int32x4_t absLap = vabsq_s32(lap);
            energy += static_cast<uint64_t>(vaddvq_s32(absLap));
            count += 4;
        }
#endif
        for (; x < x1 - 2; x += 8) {
            int32_t lap = 4 * static_cast<int32_t>(rowC[x])
                - static_cast<int32_t>(rowC[x - 2])
                - static_cast<int32_t>(rowC[x + 2])
                - static_cast<int32_t>(rowU[x])
                - static_cast<int32_t>(rowD[x]);
            energy += static_cast<uint64_t>(lap < 0 ? -lap : lap);
            ++count;
        }
    }
    return (count > 0) ? (static_cast<double>(energy) / static_cast<double>(count)) : 0.0;
}

void buildGreenPyramid4Neon(
    const uint16_t* raw,
    int width,
    int height,
    int rowStridePixels,
    int cfaPattern,
    float blackLevel,
    float invRange,
    float gainMatch,
    Pyramid4& outPyr) {
    const int w0 = width / 2;
    const int h0 = height / 2;
    outPyr.w[0] = w0;
    outPyr.h[0] = h0;
    outPyr.level[0].resize(static_cast<size_t>(w0) * h0);

    // Row 2y green column index: 1 for RGGB(0) & BGGR(3), 0 for GRBG(1) & GBRG(2)
    const int gEvenCol = (cfaPattern == 0 || cfaPattern == 3) ? 1 : 0;
    const int gOddCol = 1 - gEvenCol;
    const float scale = invRange * gainMatch;

    float* dst0 = outPyr.level[0].data();
    for (int y = 0; y < h0; ++y) {
        const uint16_t* rowEven = raw + static_cast<size_t>(2 * y) * rowStridePixels;
        const uint16_t* rowOdd = raw + static_cast<size_t>(2 * y + 1) * rowStridePixels;
        float* outRow = dst0 + static_cast<size_t>(y) * w0;
        int x = 0;
#if LUMAPRO_USE_NEON
        const float32x4_t vBlk = vdupq_n_f32(blackLevel);
        const float32x4_t vScale = vdupq_n_f32(scale);
        const float32x4_t vZero = vdupq_n_f32(0.0f);
        const float32x4_t vMax = vdupq_n_f32(2.5f);
        for (; x + 8 <= w0; x += 8) {
            uint16x8x2_t e2 = vld2q_u16(rowEven + 2 * x);
            uint16x8x2_t o2 = vld2q_u16(rowOdd + 2 * x);
            uint16x8_t g0 = (gEvenCol == 1) ? e2.val[1] : e2.val[0];
            uint16x8_t g1 = (gOddCol == 1) ? o2.val[1] : o2.val[0];
            uint16x8_t gAvg = vrhaddq_u16(g0, g1);

            float32x4_t lo = vcvtq_f32_u32(vmovl_u16(vget_low_u16(gAvg)));
            float32x4_t hi = vcvtq_f32_u32(vmovl_u16(vget_high_u16(gAvg)));
            lo = vmaxq_f32(vZero, vminq_f32(vMax, vmulq_f32(vsubq_f32(lo, vBlk), vScale)));
            hi = vmaxq_f32(vZero, vminq_f32(vMax, vmulq_f32(vsubq_f32(hi, vBlk), vScale)));
            vst1q_f32(outRow + x, lo);
            vst1q_f32(outRow + x + 4, hi);
        }
#endif
        for (; x < w0; ++x) {
            float g = 0.5f * (static_cast<float>(rowEven[2 * x + gEvenCol]) +
                              static_cast<float>(rowOdd[2 * x + gOddCol]));
            outRow[x] = std::clamp((g - blackLevel) * scale, 0.0f, 2.5f);
        }
    }

    for (int lvl = 1; lvl < 4; ++lvl) {
        int prevW = outPyr.w[lvl - 1];
        int prevH = outPyr.h[lvl - 1];
        int curW = std::max(16, prevW / 2);
        int curH = std::max(16, prevH / 2);
        outPyr.w[lvl] = curW;
        outPyr.h[lvl] = curH;
        outPyr.level[lvl].resize(static_cast<size_t>(curW) * curH);
        downsample2x2Neon(
            outPyr.level[lvl - 1].data(), prevW, prevH,
            outPyr.level[lvl].data(), curW, curH);
    }
}

void prepareReferenceContextNeon(
    const uint16_t* refRaw,
    int width,
    int height,
    int rowStridePixels,
    int cfaPattern,
    float blackLevel,
    float whiteLevel,
    ReferenceAlignContext& outCtx) {
    outCtx.rawWidth = width;
    outCtx.rawHeight = height;
    outCtx.cfaPattern = cfaPattern;
    outCtx.blackLevel = blackLevel;
    const float range = std::max(255.0f, whiteLevel - blackLevel);
    outCtx.invRange = 1.0f / range;

    buildGreenPyramid4Neon(
        refRaw, width, height, rowStridePixels, cfaPattern,
        blackLevel, outCtx.invRange, 1.0f, outCtx.pyr);

    const int w0 = outCtx.pyr.w[0];
    const int h0 = outCtx.pyr.h[0];
    const float* l0 = outCtx.pyr.level[0].data();
    outCtx.gradX.assign(static_cast<size_t>(w0) * h0, 0.0f);
    outCtx.gradY.assign(static_cast<size_t>(w0) * h0, 0.0f);

    // Central differences Ix, Iy on L0 with NEON
    for (int y = 1; y < h0 - 1; ++y) {
        const float* rPrev = l0 + static_cast<size_t>(y - 1) * w0;
        const float* rCur = l0 + static_cast<size_t>(y) * w0;
        const float* rNext = l0 + static_cast<size_t>(y + 1) * w0;
        float* gxOut = outCtx.gradX.data() + static_cast<size_t>(y) * w0;
        float* gyOut = outCtx.gradY.data() + static_cast<size_t>(y) * w0;
        int x = 1;
#if LUMAPRO_USE_NEON
        const float32x4_t half = vdupq_n_f32(0.5f);
        for (; x + 4 < w0 - 1; x += 4) {
            float32x4_t xm = vld1q_f32(rCur + x - 1);
            float32x4_t xp = vld1q_f32(rCur + x + 1);
            float32x4_t ym = vld1q_f32(rPrev + x);
            float32x4_t yp = vld1q_f32(rNext + x);
            vst1q_f32(gxOut + x, vmulq_f32(vsubq_f32(xp, xm), half));
            vst1q_f32(gyOut + x, vmulq_f32(vsubq_f32(yp, ym), half));
        }
#endif
        for (; x < w0 - 1; ++x) {
            gxOut[x] = 0.5f * (rCur[x + 1] - rCur[x - 1]);
            gyOut[x] = 0.5f * (rNext[x] - rPrev[x]);
        }
    }

    // Precompute per-tile 2x2 Inverse-Compositional Hessian H = sum([Ix^2, IxIy; IxIy, Iy^2])
    const int margin = 24;
    const int tileW = (w0 + kAlignTilesX - 1) / kAlignTilesX;
    const int tileH = (h0 + kAlignTilesY - 1) / kAlignTilesY;

    for (int ty = 0; ty < kAlignTilesY; ++ty) {
        int y0 = std::max(margin, ty * tileH);
        int y1 = std::min(h0 - margin, (ty + 1) * tileH);
        for (int tx = 0; tx < kAlignTilesX; ++tx) {
            int x0 = std::max(margin, tx * tileW);
            int x1 = std::min(w0 - margin, (tx + 1) * tileW);
            TileHessian& th = outCtx.tiles[ty * kAlignTilesX + tx];
            th.x0 = x0;
            th.y0 = y0;
            th.x1 = x1;
            th.y1 = y1;
            th.valid = false;
            if (x1 - x0 < 24 || y1 - y0 < 24) continue;

            double h00 = 0.0, h01 = 0.0, h11 = 0.0;
            for (int y = y0; y < y1; y += 2) {
                const float* gx = outCtx.gradX.data() + static_cast<size_t>(y) * w0;
                const float* gy = outCtx.gradY.data() + static_cast<size_t>(y) * w0;
                for (int x = x0; x < x1; x += 2) {
                    double ix = gx[x];
                    double iy = gy[x];
                    h00 += ix * ix;
                    h01 += ix * iy;
                    h11 += iy * iy;
                }
            }
            // Tikhonov regularization prevents flat walls/sky from exploding IC-LK updates
            constexpr double kReg = 1e-3;
            h00 += kReg;
            h11 += kReg;
            double det = h00 * h11 - h01 * h01;
            if (det > 1e-6) {
                th.invH00 = static_cast<float>(h11 / det);
                th.invH01 = static_cast<float>(-h01 / det);
                th.invH11 = static_cast<float>(h00 / det);
                th.valid = true;
            }
        }
    }
}

void alignFramePyramidIclkNeon(
    const ReferenceAlignContext& refCtx,
    const uint16_t* curRaw,
    int curRowStridePixels,
    float gainMatch,
    float* outFlow160) {
    if (!curRaw || !outFlow160) return;

    Pyramid4 curPyr;
    buildGreenPyramid4Neon(
        curRaw, refCtx.rawWidth, refCtx.rawHeight, curRowStridePixels,
        refCtx.cfaPattern, refCtx.blackLevel, refCtx.invRange, gainMatch, curPyr);

    // -------------------------------------------------------------------------
    // Stage 1: 4-Level Coarse-to-Fine Global NEON SSD (handles up to +-64 full-res px!)
    // -------------------------------------------------------------------------
    int gDx = 0;
    int gDy = 0;
    for (int lvl = 3; lvl >= 1; --lvl) {
        gDx *= 2;
        gDy *= 2;
        const int lw = refCtx.pyr.w[lvl];
        const int lh = refCtx.pyr.h[lvl];
        const int radius = (lvl == 3) ? 4 : 2;
        const int margin = std::max(8, radius + std::max(std::abs(gDx), std::abs(gDy)) + 4);
        if (lw <= margin * 2 + 16 || lh <= margin * 2 + 16) continue;

        const int roiW = std::min(lw - margin * 2, lw / 2);
        const int roiH = std::min(lh - margin * 2, lh / 2);
        const int rx0 = (lw - roiW) / 2;
        const int ry0 = (lh - roiH) / 2;
        const int stepY = (lvl == 1) ? 2 : 1;

        const float* rImg = refCtx.pyr.level[lvl].data();
        const float* cImg = curPyr.level[lvl].data();

        int bestDx = gDx;
        int bestDy = gDy;
        float bestErr = 1e30f;

        for (int dy = gDy - radius; dy <= gDy + radius; ++dy) {
            if (ry0 + dy < 0 || ry0 + dy + roiH >= lh) continue;
            for (int dx = gDx - radius; dx <= gDx + radius; ++dx) {
                if (rx0 + dx < 0 || rx0 + dx + roiW >= lw) continue;
                float err = patchSsdNeon(rImg, lw, rx0, ry0, cImg, lw, rx0 + dx, ry0 + dy, roiW, roiH, stepY);
                if (err < bestErr) {
                    bestErr = err;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
        gDx = bestDx;
        gDy = bestDy;
    }

    // Scale global shift from L1 to L0 (half-res Green coordinates)
    const int globalDxL0 = std::clamp(gDx * 2, -40, 40);
    const int globalDyL0 = std::clamp(gDy * 2, -40, 40);

    // -------------------------------------------------------------------------
    // Stage 2 + 3: Local 10x8 Tile Refinement (L1 -> L0) + Inverse-Compositional Lucas-Kanade (<0.01 px)
    // -------------------------------------------------------------------------
    float rawDxFull[kAlignTileCount];
    float rawDyFull[kAlignTileCount];

    const int w0 = refCtx.pyr.w[0];
    const int h0 = refCtx.pyr.h[0];
    const int w1 = refCtx.pyr.w[1];
    const int h1 = refCtx.pyr.h[1];
    const float* refL0 = refCtx.pyr.level[0].data();
    const float* curL0 = curPyr.level[0].data();
    const float* refL1 = refCtx.pyr.level[1].data();
    const float* curL1 = curPyr.level[1].data();
    const float* gradX = refCtx.gradX.data();
    const float* gradY = refCtx.gradY.data();

    for (int idx = 0; idx < kAlignTileCount; ++idx) {
        const TileHessian& th = refCtx.tiles[idx];
        if (!th.valid) {
            rawDxFull[idx] = static_cast<float>(globalDxL0 * 2);
            rawDyFull[idx] = static_cast<float>(globalDyL0 * 2);
            continue;
        }

        // Local L1 integer refinement around global shift (+-2 on L1 = +-8 full-res px)
        int tDxL1 = globalDxL0 / 2;
        int tDyL1 = globalDyL0 / 2;
        {
            int x0_1 = std::max(4, th.x0 / 2);
            int y0_1 = std::max(4, th.y0 / 2);
            int pw1 = std::min(w1 - 4 - x0_1, (th.x1 - th.x0) / 2);
            int ph1 = std::min(h1 - 4 - y0_1, (th.y1 - th.y0) / 2);
            if (pw1 >= 16 && ph1 >= 16) {
                int bDx = tDxL1;
                int bDy = tDyL1;
                float bErr = 1e30f;
                for (int dy = tDyL1 - 2; dy <= tDyL1 + 2; ++dy) {
                    if (y0_1 + dy < 0 || y0_1 + dy + ph1 >= h1) continue;
                    for (int dx = tDxL1 - 2; dx <= tDxL1 + 2; ++dx) {
                        if (x0_1 + dx < 0 || x0_1 + dx + pw1 >= w1) continue;
                        float e = patchSsdNeon(refL1, w1, x0_1, y0_1, curL1, w1, x0_1 + dx, y0_1 + dy, pw1, ph1, 1);
                        if (e < bErr) {
                            bErr = e;
                            bDx = dx;
                            bDy = dy;
                        }
                    }
                }
                tDxL1 = bDx;
                tDyL1 = bDy;
            }
        }

        // Local L0 integer refinement (+-1 on L0 around 2*L1)
        int baseDx = std::clamp(tDxL1 * 2, -44, 44);
        int baseDy = std::clamp(tDyL1 * 2, -44, 44);
        {
            int pw0 = th.x1 - th.x0;
            int ph0 = th.y1 - th.y0;
            int bDx = baseDx;
            int bDy = baseDy;
            float bErr = 1e30f;
            for (int dy = baseDy - 1; dy <= baseDy + 1; ++dy) {
                if (th.y0 + dy < 2 || th.y1 + dy >= h0 - 2) continue;
                for (int dx = baseDx - 1; dx <= baseDx + 1; ++dx) {
                    if (th.x0 + dx < 2 || th.x1 + dx >= w0 - 2) continue;
                    float e = patchSsdNeon(refL0, w0, th.x0, th.y0, curL0, w0, th.x0 + dx, th.y0 + dy, pw0, ph0, 2);
                    if (e < bErr) {
                        bErr = e;
                        bDx = dx;
                        bDy = dy;
                    }
                }
            }
            baseDx = bDx;
            baseDy = bDy;
        }

        // Inverse-Compositional Lucas-Kanade (IC-LK) Gauss-Newton Sub-Pixel Refinement (5 iterations)
        float dx = static_cast<float>(baseDx);
        float dy = static_cast<float>(baseDy);
        constexpr float kHuberDelta = 0.08f;

        for (int iter = 0; iter < 5; ++iter) {
            double bx = 0.0;
            double by = 0.0;
            for (int y = th.y0; y < th.y1; y += 2) {
                const float fy = static_cast<float>(y) + dy;
                if (fy < 1.0f || fy >= static_cast<float>(h0 - 2)) continue;
                const size_t rowOff = static_cast<size_t>(y) * w0;
                const float* rRow = refL0 + rowOff;
                const float* gxRow = gradX + rowOff;
                const float* gyRow = gradY + rowOff;

                for (int x = th.x0; x < th.x1; x += 2) {
                    const float fx = static_cast<float>(x) + dx;
                    if (fx < 1.0f || fx >= static_cast<float>(w0 - 2)) continue;
                    float warped = sampleBilinear(curL0, w0, h0, fx, fy);
                    float r = warped - rRow[x];
                    float ar = std::fabs(r);
                    // Huber robust weight prevents moving foreground edges/speculars from biasing static tile flow
                    float w = (ar <= kHuberDelta) ? 1.0f : (kHuberDelta / ar);
                    float wr = w * r;
                    bx += static_cast<double>(wr * gxRow[x]);
                    by += static_cast<double>(wr * gyRow[x]);
                }
            }

            float ddx = -static_cast<float>(th.invH00 * bx + th.invH01 * by);
            float ddy = -static_cast<float>(th.invH01 * bx + th.invH11 * by);
            if (!std::isfinite(ddx) || !std::isfinite(ddy)) break;
            ddx = std::clamp(ddx, -0.75f, 0.75f);
            ddy = std::clamp(ddy, -0.75f, 0.75f);
            dx += ddx;
            dy += ddy;
            // Clamp total sub-pixel drift around integer L0 minimum
            dx = std::clamp(dx, static_cast<float>(baseDx) - 1.25f, static_cast<float>(baseDx) + 1.25f);
            dy = std::clamp(dy, static_cast<float>(baseDy) - 1.25f, static_cast<float>(baseDy) + 1.25f);
            if (std::fabs(ddx) + std::fabs(ddy) < 0.002f) break;
        }

        // Convert half-res Green coordinates to full-res Bayer sensor pixels
        rawDxFull[idx] = std::clamp(dx * 2.0f, -64.0f, 64.0f);
        rawDyFull[idx] = std::clamp(dy * 2.0f, -64.0f, 64.0f);
    }

    // -------------------------------------------------------------------------
    // Stage 4: 3x3 Spatial Median Outlier Clamp (protects flat walls while keeping parallax!)
    // -------------------------------------------------------------------------
    float nbX[9];
    float nbY[9];
    for (int ty = 0; ty < kAlignTilesY; ++ty) {
        for (int tx = 0; tx < kAlignTilesX; ++tx) {
            int n = 0;
            for (int oy = -1; oy <= 1; ++oy) {
                int ny = std::clamp(ty + oy, 0, kAlignTilesY - 1);
                for (int ox = -1; ox <= 1; ++ox) {
                    int nx = std::clamp(tx + ox, 0, kAlignTilesX - 1);
                    int ni = ny * kAlignTilesX + nx;
                    nbX[n] = rawDxFull[ni];
                    nbY[n] = rawDyFull[ni];
                    ++n;
                }
            }
            std::sort(nbX, nbX + n);
            std::sort(nbY, nbY + n);
            float medX = nbX[n / 2];
            float medY = nbY[n / 2];
            int idx = ty * kAlignTilesX + tx;
            float fx = (std::fabs(rawDxFull[idx] - medX) > 2.5f) ? medX : rawDxFull[idx];
            float fy = (std::fabs(rawDyFull[idx] - medY) > 2.5f) ? medY : rawDyFull[idx];
            outFlow160[idx * 2] = fx;
            outFlow160[idx * 2 + 1] = fy;
        }
    }
}

AutoExposureStats computeGreenAutoExposureNeon(
    const uint16_t* refRaw,
    int width,
    int height,
    int rowStridePixels,
    int cfaPattern,
    float blackLevel,
    float whiteLevel,
    int lscCols,
    int lscRows,
    const float* lscRgba) {
    AutoExposureStats out;
    if (!refRaw || width < 32 || height < 32) return out;

    const float range = std::max(255.0f, whiteLevel - blackLevel);
    const float invRange = 1.0f / range;
    const int greenParity = greenParityForCfa(cfaPattern);

    std::vector<float> samples;
    samples.reserve(3200);

    const int yStep = std::max(2, (height / 48) & ~1);
    const int xStep = std::max(2, (width / 64) & ~1);
    const float invW = 1.0f / static_cast<float>(std::max(1, width - 1));
    const float invH = 1.0f / static_cast<float>(std::max(1, height - 1));

    for (int y = 0; y < height; y += yStep) {
        const uint16_t* row = refRaw + static_cast<size_t>(y) * rowStridePixels;
        const int gOff = ((y & 1) == greenParity) ? 0 : 1;
        const float vNorm = static_cast<float>(y) * invH;
        for (int x = gOff; x < width; x += xStep) {
            float v = static_cast<float>(row[x]);
            float uNorm = static_cast<float>(x) * invW;
            float lin = std::clamp((v - blackLevel) * invRange, 0.0f, 1.0f)
                * sampleLscGreen(lscCols, lscRows, lscRgba, uNorm, vNorm);
            samples.push_back(std::clamp(lin, 0.0f, 2.0f));
        }
    }

    if (samples.size() < 32) return out;
    std::sort(samples.begin(), samples.end());

    auto pct = [&](double p) -> float {
        size_t i = std::min(samples.size() - 1, static_cast<size_t>(samples.size() * p));
        return samples[i];
    };

    float p015 = std::max(0.0f, pct(0.015));
    float p50 = std::max(0.015f, pct(0.50));
    float p90 = std::max(0.05f, pct(0.90));
    float p98 = std::max(0.08f, pct(0.98));

    // Daylight sky-density protection: when scenes are bright outdoors (p90 > 0.36), keep
    // mid-gray at 0.205 and surface ceiling at 0.84 so blue skies & foliage keep deep,
    // natural density instead of washing out pale/"watery" (indoor/dim p90 <= 0.36 stays 100% identical to v14.0.1!).
    const float brightBlend = std::clamp((p90 - 0.36f) / 0.28f, 0.0f, 1.0f);
    const float midTarget = 0.245f - 0.040f * brightBlend;
    const float surfCeilNum = 0.92f - 0.08f * brightBlend;
    float gainForMid = midTarget / p50;
    float maxGainForSurfaces = std::clamp(surfCeilNum / p90, 0.78f, 4.6f);
    float maxGainForHighlights = std::clamp(1.85f / p98, 1.00f, 4.8f);
    float ceiling = std::min(maxGainForSurfaces, maxGainForHighlights);
    float chosen = std::clamp(std::min(gainForMid, ceiling), 0.65f, 4.6f);
    float blackFloor = std::clamp(p015 * chosen * 0.34f, 0.0018f, 0.0068f);

    out.autoExposureGain = chosen;
    out.maxHighlightGain = ceiling;
    out.blackFloor = blackFloor;
    return out;
}

} // namespace lumapro
