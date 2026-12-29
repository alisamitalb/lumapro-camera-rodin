#pragma once

#include <cstdint>
#include <vector>

namespace lumapro {

constexpr int kAlignTilesX = 10;
constexpr int kAlignTilesY = 8;
constexpr int kAlignTileCount = kAlignTilesX * kAlignTilesY; // 80 tiles -> 160 floats

struct Pyramid4 {
    int w[4] = {0, 0, 0, 0};
    int h[4] = {0, 0, 0, 0};
    std::vector<float> level[4];
};

struct TileHessian {
    int x0 = 0;
    int y0 = 0;
    int x1 = 0;
    int y1 = 0;
    float invH00 = 0.0f;
    float invH01 = 0.0f;
    float invH11 = 0.0f;
    bool valid = false;
};

struct ReferenceAlignContext {
    int rawWidth = 0;
    int rawHeight = 0;
    int cfaPattern = 3; // Default BGGR (verified on POCO X7 Pro rodin)
    float blackLevel = 64.0f;
    float invRange = 1.0f / 959.0f;

    Pyramid4 pyr;
    std::vector<float> gradX; // L0 central gradient Ix
    std::vector<float> gradY; // L0 central gradient Iy
    TileHessian tiles[kAlignTileCount];
};

struct AutoExposureStats {
    float autoExposureGain = 1.45f;
    float maxHighlightGain = 2.80f;
    float blackFloor = 0.0028f;
};

/**
 * Center-weighted Green Laplacian sharpness energy on raw 16-bit Bayer plane.
 * Uses ARMv8/v9 NEON vector instructions (~0.15ms on Cortex-A725 for 4096x3072).
 */
double measureGreenSharpnessNeon(
    const uint16_t* raw,
    int width,
    int height,
    int rowStridePixels,
    int cfaPattern);

/**
 * Extracts half-resolution (w/2 x h/2) Green plane = 0.5*(Gr + Gb) normalized to [0,1]
 * with optional exposure gainMatch, then builds 4-level Gaussian pyramid.
 */
void buildGreenPyramid4Neon(
    const uint16_t* raw,
    int width,
    int height,
    int rowStridePixels,
    int cfaPattern,
    float blackLevel,
    float invRange,
    float gainMatch,
    Pyramid4& outPyr);

/**
 * Precomputes reference 4-level pyramid, L0 spatial gradients (Ix, Iy), and
 * per-tile Inverse-Compositional Lucas-Kanade 2x2 Hessians once per burst.
 */
void prepareReferenceContextNeon(
    const uint16_t* refRaw,
    int width,
    int height,
    int rowStridePixels,
    int cfaPattern,
    float blackLevel,
    float whiteLevel,
    ReferenceAlignContext& outCtx);

/**
 * Aligns a burst frame against the prepared reference context using:
 * 1) 4-level Coarse-to-Fine Global NEON SSD (up to +-64 full-res pixels),
 * 2) Local 10x8 tile refinement (L2 -> L1 -> L0),
 * 3) Inverse-Compositional Lucas-Kanade (IC-LK) Gauss-Newton sub-pixel fit (<0.01 px),
 * 4) 3x3 spatial median outlier clamping.
 *
 * Output `outFlow160` contains 80 (dx, dy) pairs in FULL-RES Bayer pixel coordinates
 * obeying `cur(x + dx, y + dy) ~= ref(x, y)`.
 */
void alignFramePyramidIclkNeon(
    const ReferenceAlignContext& refCtx,
    const uint16_t* curRaw,
    int curRowStridePixels,
    float gainMatch,
    float* outFlow160);

/**
 * LSC-flattened Green percentile exposure metering matching LumaPro calibrated HDR+ curve.
 */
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
    const float* lscRgba);

} // namespace lumapro
