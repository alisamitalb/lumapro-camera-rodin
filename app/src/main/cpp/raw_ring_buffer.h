#pragma once

#include "neon_align.h"
#include "vk_compute_engine.h"

#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace lumapro {

struct BurstFrameMeta {
    int iso = 100;
    int64_t exposureNs = 16000000;
    bool forceShastaDark = false;
};

struct RawRingSlot {
    AImage* image = nullptr;
    AHardwareBuffer* ahb = nullptr;
    int64_t timestampNs = 0;
    int width = 0;
    int height = 0;
    int rowStridePixels = 0;
    size_t bufferBytes = 0;
    uint32_t ahbFormat = 0;
    uint64_t ahbUsage = 0;

    void* lockedPtr = nullptr;
    bool lockedViaAhb = false;
    bool lockedViaPlane = false;

    int iso = 0;
    int64_t exposureNs = 0;
    bool metaAttached = false;
    bool forceShastaDark = false;
    double sharpness = 0.0;

    RawRingSlot() = default;
    RawRingSlot(const RawRingSlot&) = delete;
    RawRingSlot& operator=(const RawRingSlot&) = delete;
    RawRingSlot(RawRingSlot&& other) noexcept;
    RawRingSlot& operator=(RawRingSlot&& other) noexcept;
    ~RawRingSlot();

    bool lockForCpu();
    void unlockFromCpu();
    void releaseImage();
};

struct AlignedFrameView {
    void* dataPtr = nullptr;
    size_t dataBytes = 0;
    int rowStridePixels = 0;
    float flowGrid[kAlignTileCount * 2] = {};
    float gainMatch = 1.0f;
    bool isReference = false;
    bool isShastaDark = false;
    uint32_t ahbFormat = 0;
    uint64_t ahbUsage = 0;
    bool mappedViaAhbLock = false;
};

struct FinalizedNativeBurst {
    uint64_t burstId = 0;
    int width = 0;
    int height = 0;
    int refIso = 100;
    int64_t refExposureNs = 16000000;
    int64_t refTimestampNs = 0;
    bool hadHighlightBracket = false;
    AutoExposureStats aeStats;
    int totalReceived = 0;
    int keptCount = 0;
    int evictedCount = 0;
    double alignDurationMs = 0.0;
    std::string mappingMode;
    std::vector<AlignedFrameView> frames;
};

struct RawRingInfo {
    int width = 0;
    int height = 0;
    int maxImages = 0;
    int maxPinnedSlots = 0;
    uint64_t usageFlags = 0;
    std::string usageLabel;
};

struct NativeVulkanDevelopSummary {
    bool ok = false;
    int outWidth = 0;
    int outHeight = 0;
    int refIso = 100;
    int64_t refExposureNs = 16000000;
    int64_t refTimestampNs = 0;
    bool hadHighlightBracket = false;
    bool dngRaw16Written = false;
    bool usedCustomLut = false;
    int keptFrames = 0;
    int zeroCopyAhbFrames = 0;
    double alignDurationMs = 0.0;
    double vkDurationMs = 0.0;
    double jpegDurationMs = 0.0;
    size_t jpegBytes = 0;
    std::vector<uint8_t> thumbRgba160;
    std::string errorMsg;
};

class NativeRawRing : public std::enable_shared_from_this<NativeRawRing> {
public:
    using FrameCallback = std::function<void(int receivedCount, int keptCount, int targetCount)>;

    static std::shared_ptr<NativeRawRing> create(
        int width,
        int height,
        int desiredMaxImages,
        FrameCallback onFrameCb);

    ~NativeRawRing();

    NativeRawRing(const NativeRawRing&) = delete;
    NativeRawRing& operator=(const NativeRawRing&) = delete;

    ANativeWindow* getWindow() const { return window_; }
    RawRingInfo info() const;

    bool startBurst(
        int targetCount,
        bool usesShasta,
        bool isNightMode,
        int cfaPattern,
        float blackLevel,
        float whiteLevel,
        bool hdrPlusEnhanced,
        int fallbackIso,
        int64_t fallbackExpNs);

    void cancelBurst();

    void attachCaptureResult(int64_t timestampNs, int iso, int64_t exposureNs, bool forceShastaDark);

    int getBurstReceivedCount() const;
    int getBurstKeptCount() const;

    /**
     * Phase 4 Unified End-to-End Zero-Copy Pipeline (Photo 50MP/12MP, Night Mode RAW, RAW+DNG, 3D LUT):
     * 1) Runs 4-thread ARMv9 NEON 4-Level Pyramid IC-LK alignment on active burst slots,
     * 2) Optionally packs the sharpest Lucky-Imaging Reference RAW16 directly into caller's DirectByteBuffer for DNG,
     * 3) Unlocks AHardwareBuffers immediately so Mali-G720 imports them zero-copy as VK_FORMAT_R16_UINT,
     * 4) Dispatches Vulkan 1.3 Compute strips (with optional 3D .cube LUT & Night LTM) -> Streaming Q98 JPEG to `outFd`,
     * 5) Immediately releases all AImage* slots back to AImageReader (0 MB Java Bitmap Heap, 0 OOM!).
     */
    NativeVulkanDevelopSummary finalizeAndDevelopVulkan(
        const float blackLevel4[4],
        const float awbGains[3],
        const float ccmColumnMajor[9],
        int lscCols,
        int lscRows,
        const float* lscRgba,
        float photoRawGain,
        int sensorRotation,
        bool mirrorX,
        float zoomRatio,
        float upscaleFactor,
        const VkGradeParams& grade,
        uint8_t* outDngRaw16Dst,
        size_t outDngRaw16Capacity,
        int outFd);

    void shutdown();

private:
    NativeRawRing() = default;
    static void onImageAvailableStatic(void* context, AImageReader* reader);
    void onImageAvailable(AImageReader* reader);

    bool finalizeSabreBurstInternal(
        int lscCols,
        int lscRows,
        const float* lscRgba,
        FinalizedNativeBurst& outBurst,
        std::vector<RawRingSlot>& outLockedSlots);

    AImageReader* reader_ = nullptr;
    ANativeWindow* window_ = nullptr;
    RawRingInfo info_;
    FrameCallback onFrameCb_;
    AImageReader_ImageListener listener_{};

    mutable std::mutex mtx_;
    std::mutex callbackMtx_;
    bool shutdownRequested_ = false;
    bool burstActive_ = false;
    int targetCount_ = 0;
    bool usesShasta_ = false;
    bool isNightMode_ = false;
    int cfaPattern_ = 3;
    float blackLevel_ = 64.0f;
    float whiteLevel_ = 1023.0f;
    bool hdrPlusEnhanced_ = true;
    int fallbackIso_ = 100;
    int64_t fallbackExpNs_ = 16000000;

    int totalReceivedCount_ = 0;
    int evictedCount_ = 0;
    std::vector<RawRingSlot> activeSlots_;
    std::unordered_map<int64_t, BurstFrameMeta> pendingMetaByTs_;
};

} // namespace lumapro
