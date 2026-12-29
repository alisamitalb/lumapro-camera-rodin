#include "raw_ring_buffer.h"

#include <android/api-level.h>
#include <android/log.h>
#include <poll.h>
#include <sys/resource.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <thread>
#include <utility>

namespace lumapro {

namespace {

constexpr const char* kLogTag = "LumaProNativeRing";
constexpr uint32_t kHalPixelFormatRaw16 = 0x20;
constexpr uint64_t kUsageGpuDataBuffer = 1ULL << 24; // AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER (API 29+)
std::atomic<uint64_t> gGlobalBurstIdCounter {1};

void waitAndCloseFence(int fenceFd) {
    if (fenceFd < 0) return;
    struct pollfd pfd {};
    pfd.fd = fenceFd;
    pfd.events = POLLIN;
    int rc = poll(&pfd, 1, 2000);
    if (rc <= 0) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "acquireFence wait rc=%d fd=%d", rc, fenceFd);
    }
    close(fenceFd);
}

} // namespace

RawRingSlot::RawRingSlot(RawRingSlot&& other) noexcept
    : image(other.image),
      ahb(other.ahb),
      timestampNs(other.timestampNs),
      width(other.width),
      height(other.height),
      rowStridePixels(other.rowStridePixels),
      bufferBytes(other.bufferBytes),
      ahbFormat(other.ahbFormat),
      ahbUsage(other.ahbUsage),
      lockedPtr(other.lockedPtr),
      lockedViaAhb(other.lockedViaAhb),
      lockedViaPlane(other.lockedViaPlane),
      iso(other.iso),
      exposureNs(other.exposureNs),
      metaAttached(other.metaAttached),
      forceShastaDark(other.forceShastaDark),
      sharpness(other.sharpness) {
    other.image = nullptr;
    other.ahb = nullptr;
    other.lockedPtr = nullptr;
    other.lockedViaAhb = false;
    other.lockedViaPlane = false;
}

RawRingSlot& RawRingSlot::operator=(RawRingSlot&& other) noexcept {
    if (this != &other) {
        releaseImage();
        image = other.image;
        ahb = other.ahb;
        timestampNs = other.timestampNs;
        width = other.width;
        height = other.height;
        rowStridePixels = other.rowStridePixels;
        bufferBytes = other.bufferBytes;
        ahbFormat = other.ahbFormat;
        ahbUsage = other.ahbUsage;
        lockedPtr = other.lockedPtr;
        lockedViaAhb = other.lockedViaAhb;
        lockedViaPlane = other.lockedViaPlane;
        iso = other.iso;
        exposureNs = other.exposureNs;
        metaAttached = other.metaAttached;
        forceShastaDark = other.forceShastaDark;
        sharpness = other.sharpness;

        other.image = nullptr;
        other.ahb = nullptr;
        other.lockedPtr = nullptr;
        other.lockedViaAhb = false;
        other.lockedViaPlane = false;
    }
    return *this;
}

RawRingSlot::~RawRingSlot() {
    releaseImage();
}

bool RawRingSlot::lockForCpu() {
    if (lockedPtr != nullptr) return true;
    if (!image) return false;

    // Path 1: Direct zero-copy AHardwareBuffer_lock (clean lock/unlock lifecycle for Phase 3 Vulkan handoff)
    if (ahb != nullptr) {
        AHardwareBuffer_Desc desc {};
        AHardwareBuffer_describe(ahb, &desc);
        ahbFormat = desc.format;
        ahbUsage = desc.usage;

        int candidateStridePx = 0;
        size_t candidateBytes = 0;
        if (desc.format == kHalPixelFormatRaw16 &&
            static_cast<int>(desc.stride) >= width &&
            static_cast<int>(desc.height) >= height) {
            candidateStridePx = static_cast<int>(desc.stride);
            candidateBytes = static_cast<size_t>(candidateStridePx) * static_cast<size_t>(height) * 2ULL;
        } else if (desc.format == AHARDWAREBUFFER_FORMAT_BLOB &&
                   static_cast<size_t>(desc.width) >= static_cast<size_t>(width) * static_cast<size_t>(height) * 2ULL) {
            candidateStridePx = width;
            candidateBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * 2ULL;
        } else if (static_cast<int>(desc.stride) >= width && static_cast<int>(desc.height) >= height) {
            candidateStridePx = static_cast<int>(desc.stride);
            candidateBytes = static_cast<size_t>(candidateStridePx) * static_cast<size_t>(height) * 2ULL;
        }

        if (candidateStridePx > 0 && candidateBytes > 0) {
            void* vaddr = nullptr;
            int rc = AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, &vaddr);
            if (rc == 0 && vaddr != nullptr) {
                lockedPtr = vaddr;
                rowStridePixels = candidateStridePx;
                bufferBytes = candidateBytes;
                lockedViaAhb = true;
                lockedViaPlane = false;
                return true;
            }
        }
    }

    // Path 2: Fallback to libmediandk AImage_getPlaneData (still zero-copy mmap, auto-unlocked on AImage_delete)
    uint8_t* planeData = nullptr;
    int planeLen = 0;
    int32_t rowStrideBytes = 0;
    if (AImage_getPlaneData(image, 0, &planeData, &planeLen) == AMEDIA_OK &&
        AImage_getPlaneRowStride(image, 0, &rowStrideBytes) == AMEDIA_OK &&
        planeData != nullptr &&
        planeLen >= width * height * 2 &&
        rowStrideBytes >= width * 2 &&
        (rowStrideBytes % 2) == 0) {
        lockedPtr = planeData;
        rowStridePixels = rowStrideBytes / 2;
        bufferBytes = static_cast<size_t>(planeLen);
        lockedViaAhb = false;
        lockedViaPlane = true;
        return true;
    }

    return false;
}

void RawRingSlot::unlockFromCpu() {
    if (lockedViaAhb && ahb != nullptr) {
        AHardwareBuffer_unlock(ahb, nullptr);
        lockedViaAhb = false;
        lockedPtr = nullptr;
    }
    // Note: lockedViaPlane stays mapped until AImage_delete(image) releases it.
}

void RawRingSlot::releaseImage() {
    unlockFromCpu();
    lockedPtr = nullptr;
    lockedViaPlane = false;
    ahb = nullptr;
    if (image != nullptr) {
        AImage_delete(image);
        image = nullptr;
    }
}

std::shared_ptr<NativeRawRing> NativeRawRing::create(
    int width,
    int height,
    int desiredMaxImages,
    FrameCallback onFrameCb) {
    if (width <= 0 || height <= 0) return nullptr;

    auto ring = std::shared_ptr<NativeRawRing>(new NativeRawRing());
    ring->onFrameCb_ = std::move(onFrameCb);

    const int apiLevel = android_get_device_api_level();
    struct UsageCandidate {
        uint64_t flags;
        const char* label;
        int minApi;
    };
    const UsageCandidate usageCandidates[] = {
        {AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE,
         "CPU_READ_OFTEN|GPU_SAMPLED_IMAGE", 26},
        {AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | kUsageGpuDataBuffer,
         "CPU_READ_OFTEN|GPU_DATA_BUFFER", 29},
        {AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
         "CPU_READ_OFTEN", 26},
    };
    const int slotCandidates[] = {
        std::clamp(desiredMaxImages, 10, 24),
        18,
        14,
        10,
    };

    AImageReader* created = nullptr;
    int acceptedMaxImages = 0;
    uint64_t acceptedUsage = 0;
    std::string acceptedLabel;

    for (const auto& uc : usageCandidates) {
        if (apiLevel < uc.minApi) continue;
        for (int slots : slotCandidates) {
            AImageReader* tmp = nullptr;
            media_status_t st = AImageReader_newWithUsage(
                width, height, AIMAGE_FORMAT_RAW16, uc.flags, slots, &tmp);
            if (st == AMEDIA_OK && tmp != nullptr) {
                created = tmp;
                acceptedMaxImages = slots;
                acceptedUsage = uc.flags;
                acceptedLabel = uc.label;
                break;
            }
            if (tmp != nullptr) AImageReader_delete(tmp);
        }
        if (created != nullptr) break;
    }

    if (!created) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                            "AImageReader_newWithUsage(RAW16 %dx%d) failed for all candidates", width, height);
        return nullptr;
    }

    ANativeWindow* win = nullptr;
    if (AImageReader_getWindow(created, &win) != AMEDIA_OK || win == nullptr) {
        AImageReader_delete(created);
        return nullptr;
    }

    ring->reader_ = created;
    ring->window_ = win;
    ring->info_.width = width;
    ring->info_.height = height;
    ring->info_.maxImages = acceptedMaxImages;
    ring->info_.maxPinnedSlots = std::max(4, acceptedMaxImages - 2);
    ring->info_.usageFlags = acceptedUsage;
    ring->info_.usageLabel = acceptedLabel;

    ring->listener_.context = ring.get();
    ring->listener_.onImageAvailable = &NativeRawRing::onImageAvailableStatic;
    AImageReader_setImageListener(ring->reader_, &ring->listener_);

    __android_log_print(ANDROID_LOG_INFO, kLogTag,
                        "Created RAW16 Zero-Copy Ring %dx%d slots=%d (pinMax=%d) usage=%s (0x%llx)",
                        width, height, acceptedMaxImages, ring->info_.maxPinnedSlots,
                        acceptedLabel.c_str(), static_cast<unsigned long long>(acceptedUsage));
    return ring;
}

NativeRawRing::~NativeRawRing() {
    shutdown();
    {
        std::lock_guard<std::mutex> lock(mtx_);
        activeSlots_.clear();
    }
    if (reader_ != nullptr) {
        AImageReader_delete(reader_);
        reader_ = nullptr;
        window_ = nullptr;
    }
}

void NativeRawRing::shutdown() {
    {
        std::lock_guard<std::mutex> lock(mtx_);
        if (shutdownRequested_) return;
        shutdownRequested_ = true;
        burstActive_ = false;
        onFrameCb_ = nullptr;
        if (reader_ != nullptr) {
            AImageReader_ImageListener empty {};
            AImageReader_setImageListener(reader_, &empty);
        }
        activeSlots_.clear();
        pendingMetaByTs_.clear();
    }
    // Wait for any in-flight onFrameCb_ invocation to complete before returning
    std::lock_guard<std::mutex> cbLock(callbackMtx_);
}

RawRingInfo NativeRawRing::info() const {
    return info_;
}

bool NativeRawRing::startBurst(
    int targetCount,
    bool usesShasta,
    bool isNightMode,
    int cfaPattern,
    float blackLevel,
    float whiteLevel,
    bool hdrPlusEnhanced,
    int fallbackIso,
    int64_t fallbackExpNs) {
    std::lock_guard<std::mutex> lock(mtx_);
    if (shutdownRequested_ || !reader_) return false;
    if (burstActive_) return false;

    activeSlots_.clear();
    pendingMetaByTs_.clear();

    burstActive_ = true;
    targetCount_ = std::max(1, targetCount);
    usesShasta_ = usesShasta;
    isNightMode_ = isNightMode;
    cfaPattern_ = cfaPattern;
    blackLevel_ = blackLevel;
    whiteLevel_ = whiteLevel;
    hdrPlusEnhanced_ = hdrPlusEnhanced;
    fallbackIso_ = std::max(50, fallbackIso);
    fallbackExpNs_ = std::max<int64_t>(1L, fallbackExpNs);
    totalReceivedCount_ = 0;
    evictedCount_ = 0;
    activeSlots_.reserve(static_cast<size_t>(info_.maxPinnedSlots));
    return true;
}

void NativeRawRing::cancelBurst() {
    std::lock_guard<std::mutex> lock(mtx_);
    burstActive_ = false;
    activeSlots_.clear();
    pendingMetaByTs_.clear();
    totalReceivedCount_ = 0;
    evictedCount_ = 0;
}

void NativeRawRing::attachCaptureResult(
    int64_t timestampNs,
    int iso,
    int64_t exposureNs,
    bool forceShastaDark) {
    std::lock_guard<std::mutex> lock(mtx_);
    if (!burstActive_) return;

    BurstFrameMeta meta;
    meta.iso = std::max(50, iso);
    meta.exposureNs = std::max<int64_t>(1L, exposureNs);
    meta.forceShastaDark = forceShastaDark;

    for (auto& slot : activeSlots_) {
        if (slot.timestampNs == timestampNs) {
            slot.iso = meta.iso;
            slot.exposureNs = meta.exposureNs;
            slot.forceShastaDark = slot.forceShastaDark || meta.forceShastaDark;
            slot.metaAttached = true;
            return;
        }
    }
    pendingMetaByTs_[timestampNs] = meta;
}

int NativeRawRing::getBurstReceivedCount() const {
    std::lock_guard<std::mutex> lock(mtx_);
    return totalReceivedCount_;
}

int NativeRawRing::getBurstKeptCount() const {
    std::lock_guard<std::mutex> lock(mtx_);
    return static_cast<int>(activeSlots_.size());
}

void NativeRawRing::onImageAvailableStatic(void* context, AImageReader* reader) {
    auto* self = static_cast<NativeRawRing*>(context);
    if (self) self->onImageAvailable(reader);
}

void NativeRawRing::onImageAvailable(AImageReader* reader) {
    while (true) {
        AImage* img = nullptr;
        int fenceFd = -1;
        media_status_t st = AImageReader_acquireNextImageAsync(reader, &img, &fenceFd);
        if (st == AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE || img == nullptr) {
            if (fenceFd >= 0) close(fenceFd);
            break;
        }
        if (st != AMEDIA_OK) {
            if (fenceFd >= 0) close(fenceFd);
            if (img != nullptr) AImage_delete(img);
            break;
        }

        // Fast check if burst is active
        bool active = false;
        int cfa = 3;
        bool usesShasta = false;
        int targetCount = 0;
        {
            std::lock_guard<std::mutex> lock(mtx_);
            active = burstActive_ && !shutdownRequested_;
            cfa = cfaPattern_;
            usesShasta = usesShasta_;
            targetCount = targetCount_;
        }

        if (!active) {
            if (fenceFd >= 0) close(fenceFd);
            AImage_delete(img);
            continue;
        }

        waitAndCloseFence(fenceFd);

        RawRingSlot slot;
        slot.image = img;
        int32_t w = 0, h = 0;
        AImage_getWidth(img, &w);
        AImage_getHeight(img, &h);
        AImage_getTimestamp(img, &slot.timestampNs);
        slot.width = w;
        slot.height = h;

        AHardwareBuffer* ahb = nullptr;
        if (AImage_getHardwareBuffer(img, &ahb) == AMEDIA_OK && ahb != nullptr) {
            slot.ahb = ahb;
        }

        if (w != info_.width || h != info_.height) {
            slot.releaseImage();
            continue;
        }

        // Measure ARMv9 NEON Green Laplacian sharpness (~0.15ms) while DMA-BUF is warm in cache,
        // then immediately unlock AHardwareBuffer so no CPU lock lingers during burst capture!
        if (slot.lockForCpu() && slot.lockedPtr != nullptr) {
            slot.sharpness = measureGreenSharpnessNeon(
                static_cast<const uint16_t*>(slot.lockedPtr),
                slot.width, slot.height, slot.rowStridePixels, cfa);
            slot.unlockFromCpu();
        }

        FrameCallback cbCopy;
        int receivedNow = 0;
        int keptNow = 0;
        {
            std::lock_guard<std::mutex> lock(mtx_);
            if (!burstActive_ || shutdownRequested_) {
                slot.releaseImage();
                continue;
            }

            // Pair TotalCaptureResult metadata if it already arrived
            auto it = pendingMetaByTs_.find(slot.timestampNs);
            if (it != pendingMetaByTs_.end()) {
                slot.iso = it->second.iso;
                slot.exposureNs = it->second.exposureNs;
                slot.forceShastaDark = it->second.forceShastaDark;
                slot.metaAttached = true;
                pendingMetaByTs_.erase(it);
            } else {
                slot.iso = fallbackIso_;
                slot.exposureNs = fallbackExpNs_;
            }

            int frameOrdinal = totalReceivedCount_;
            ++totalReceivedCount_;
            if (usesShasta && frameOrdinal == targetCount - 1) {
                slot.forceShastaDark = true;
            }

            // Online Lucky-Imaging Eviction: keep BufferQueue >= 2 free slots at ALL times (0 OOM, 0 stalls)!
            const int allowedActive = std::max(3, info_.maxPinnedSlots);

            if (static_cast<int>(activeSlots_.size()) < allowedActive) {
                activeSlots_.push_back(std::move(slot));
            } else {
                // Find the blurriest non-Shasta slot currently pinned
                int worstIdx = -1;
                double worstSharp = 1e30;
                for (size_t i = 0; i < activeSlots_.size(); ++i) {
                    if (!activeSlots_[i].forceShastaDark && activeSlots_[i].sharpness < worstSharp) {
                        worstSharp = activeSlots_[i].sharpness;
                        worstIdx = static_cast<int>(i);
                    }
                }
                if (worstIdx >= 0 && (slot.forceShastaDark || slot.sharpness > worstSharp)) {
                    activeSlots_[worstIdx].releaseImage();
                    activeSlots_[worstIdx] = std::move(slot);
                    ++evictedCount_;
                } else {
                    slot.releaseImage();
                    ++evictedCount_;
                }
            }

            receivedNow = totalReceivedCount_;
            keptNow = static_cast<int>(activeSlots_.size());
            cbCopy = onFrameCb_;
        }

        if (cbCopy) {
            std::lock_guard<std::mutex> cbLock(callbackMtx_);
            bool stillAlive = false;
            {
                std::lock_guard<std::mutex> lock(mtx_);
                stillAlive = !shutdownRequested_;
            }
            if (stillAlive) {
                cbCopy(receivedNow, keptNow, targetCount);
            }
        }
    }
}

bool NativeRawRing::finalizeSabreBurstInternal(
    int lscCols,
    int lscRows,
    const float* lscRgba,
    FinalizedNativeBurst& outBurst,
    std::vector<RawRingSlot>& outLockedSlots) {
    std::vector<RawRingSlot> slots;
    int cfa = 3;
    float blk = 64.0f;
    float wht = 1023.0f;
    bool hdrPlus = true;
    bool nightMode = false;
    int fallbackIso = 100;
    int64_t fallbackExpNs = 16000000;
    int totalRec = 0;
    int evicted = 0;
    uint64_t burstId = 0;

    {
        std::lock_guard<std::mutex> lock(mtx_);
        burstActive_ = false;
        if (activeSlots_.empty()) {
            pendingMetaByTs_.clear();
            return false;
        }
        // Apply any late-arrived capture results before moving slots out
        for (auto& s : activeSlots_) {
            if (!s.metaAttached) {
                auto it = pendingMetaByTs_.find(s.timestampNs);
                if (it != pendingMetaByTs_.end()) {
                    s.iso = it->second.iso;
                    s.exposureNs = it->second.exposureNs;
                    s.forceShastaDark = s.forceShastaDark || it->second.forceShastaDark;
                    s.metaAttached = true;
                }
            }
            if (s.iso <= 0) s.iso = fallbackIso_;
            if (s.exposureNs <= 0) s.exposureNs = fallbackExpNs_;
        }
        pendingMetaByTs_.clear();

        slots = std::move(activeSlots_);
        activeSlots_.clear();
        cfa = cfaPattern_;
        blk = blackLevel_;
        wht = whiteLevel_;
        hdrPlus = hdrPlusEnhanced_;
        nightMode = isNightMode_;
        fallbackIso = fallbackIso_;
        fallbackExpNs = fallbackExpNs_;
        totalRec = totalReceivedCount_;
        evicted = evictedCount_;
        burstId = gGlobalBurstIdCounter.fetch_add(1, std::memory_order_relaxed);
    }

    auto t0 = std::chrono::steady_clock::now();

    // 1. Pick the SHARPEST non-Shasta frame as Reference
    int refIdx = 0;
    double bestSharp = -1.0;
    for (size_t i = 0; i < slots.size(); ++i) {
        if (!slots[i].forceShastaDark && slots[i].sharpness > bestSharp) {
            bestSharp = slots[i].sharpness;
            refIdx = static_cast<int>(i);
        }
    }

    // 2. Lucky-Imaging Shaky Frame Rejection (Night Mode keeps more frames for deep shadow SNR!)
    std::vector<int> normalIndices;
    normalIndices.reserve(slots.size());
    for (size_t i = 0; i < slots.size(); ++i) {
        if (static_cast<int>(i) != refIdx && !slots[i].forceShastaDark) {
            normalIndices.push_back(static_cast<int>(i));
        }
    }
    std::sort(normalIndices.begin(), normalIndices.end(), [&](int a, int b) {
        return slots[a].sharpness > slots[b].sharpness;
    });

    std::vector<bool> keep(slots.size(), false);
    keep[refIdx] = true;
    const double sharpCutoff = bestSharp * (nightMode ? 0.80 : 0.86);
    const size_t minNormalKeep = nightMode ? 8U : 7U;
    for (size_t rank = 0; rank < normalIndices.size(); ++rank) {
        int idx = normalIndices[rank];
        if (rank < minNormalKeep || slots[idx].sharpness >= sharpCutoff) {
            keep[idx] = true;
        }
    }
    for (size_t i = 0; i < slots.size(); ++i) {
        if (slots[i].forceShastaDark) keep[i] = true;
    }

    // Separate kept slots (Reference first, then normal frames, then Shasta dark last)
    // and immediately delete rejected blurry slots so BufferQueue frees them right now!
    std::vector<RawRingSlot> keptSlots;
    keptSlots.reserve(slots.size());
    keptSlots.push_back(std::move(slots[refIdx]));

    std::vector<int> shastaIndices;
    for (size_t i = 0; i < slots.size(); ++i) {
        if (static_cast<int>(i) == refIdx) continue;
        if (!keep[i]) {
            slots[i].releaseImage();
            ++evicted;
            continue;
        }
        if (slots[i].forceShastaDark) {
            shastaIndices.push_back(static_cast<int>(i));
        } else {
            keptSlots.push_back(std::move(slots[i]));
        }
    }
    // Keep only the latest Shasta dark frame if multiple were flagged
    if (!shastaIndices.empty()) {
        int lastShasta = shastaIndices.back();
        for (size_t k = 0; k + 1 < shastaIndices.size(); ++k) {
            slots[shastaIndices[k]].releaseImage();
            ++evicted;
        }
        keptSlots.push_back(std::move(slots[lastShasta]));
    }
    slots.clear();

    // 3. Lock all kept DMA-BUF slots zero-copy for ARMv9 NEON alignment
    std::vector<RawRingSlot> lockedSlots;
    lockedSlots.reserve(keptSlots.size());
    for (auto& s : keptSlots) {
        if (s.lockForCpu() && s.lockedPtr != nullptr) {
            lockedSlots.push_back(std::move(s));
        } else {
            s.releaseImage();
        }
    }
    keptSlots.clear();
    if (lockedSlots.empty()) return false;

    const RawRingSlot& refSlot = lockedSlots[0];
    const double refEv = static_cast<double>(std::max(50, refSlot.iso)) *
                         static_cast<double>(std::max<int64_t>(1, refSlot.exposureNs));

    // 4. Prepare Reference 4-Level Pyramid + IC-LK Tile Hessians ONCE
    ReferenceAlignContext refCtx;
    prepareReferenceContextNeon(
        static_cast<const uint16_t*>(refSlot.lockedPtr),
        refSlot.width, refSlot.height, refSlot.rowStridePixels,
        cfa, blk, wht, refCtx);

    // 5. LSC-flattened Green Auto-Exposure metering on Reference
    AutoExposureStats aeStats = computeGreenAutoExposureNeon(
        static_cast<const uint16_t*>(refSlot.lockedPtr),
        refSlot.width, refSlot.height, refSlot.rowStridePixels,
        cfa, blk, wht, lscCols, lscRows, lscRgba);

    // 6. Prepare aligned frame descriptors and run multi-threaded ARMv9 NEON Pyramid IC-LK alignment!
    outBurst.burstId = burstId;
    outBurst.width = refSlot.width;
    outBurst.height = refSlot.height;
    outBurst.refIso = (refSlot.iso > 0) ? refSlot.iso : fallbackIso;
    outBurst.refExposureNs = (refSlot.exposureNs > 0) ? refSlot.exposureNs : fallbackExpNs;
    outBurst.refTimestampNs = refSlot.timestampNs;
    outBurst.aeStats = aeStats;
    outBurst.totalReceived = totalRec;
    outBurst.keptCount = static_cast<int>(lockedSlots.size());
    outBurst.evictedCount = evicted;
    outBurst.hadHighlightBracket = false;
    outBurst.mappingMode = refSlot.lockedViaAhb ? "AHardwareBuffer_lock(ZeroCopy)" : "AImage_plane(ZeroCopy)";
    outBurst.frames.resize(lockedSlots.size());

    // Frame 0 = Reference (zero flow)
    {
        auto& fv = outBurst.frames[0];
        fv.dataPtr = refSlot.lockedPtr;
        fv.dataBytes = refSlot.bufferBytes;
        fv.rowStridePixels = refSlot.rowStridePixels;
        std::memset(fv.flowGrid, 0, sizeof(fv.flowGrid));
        fv.gainMatch = 1.0f;
        fv.isReference = true;
        fv.isShastaDark = false;
        fv.ahbFormat = refSlot.ahbFormat;
        fv.ahbUsage = refSlot.ahbUsage;
        fv.mappedViaAhbLock = refSlot.lockedViaAhb;
    }

    for (size_t i = 1; i < lockedSlots.size(); ++i) {
        const auto& s = lockedSlots[i];
        auto& fv = outBurst.frames[i];
        const double curEv = static_cast<double>(std::max(50, s.iso)) *
                             static_cast<double>(std::max<int64_t>(1, s.exposureNs));
        const bool isDark = s.forceShastaDark || (curEv < refEv * 0.62);
        float gainMatch = 1.0f;
        if (isDark) {
            const double fallbackScale = hdrPlus ? 0.28 : 0.35;
            const double effectiveDarkEv = (curEv < refEv * 0.75) ? curEv : (refEv * fallbackScale);
            gainMatch = std::clamp(static_cast<float>(refEv / std::max(1.0, effectiveDarkEv)), 1.3f, 4.5f);
            outBurst.hadHighlightBracket = true;
        } else {
            gainMatch = std::clamp(static_cast<float>(refEv / std::max(1.0, curEv)), 0.65f, 1.45f);
        }
        fv.dataPtr = s.lockedPtr;
        fv.dataBytes = s.bufferBytes;
        fv.rowStridePixels = s.rowStridePixels;
        fv.gainMatch = gainMatch;
        fv.isReference = false;
        fv.isShastaDark = isDark;
        fv.ahbFormat = s.ahbFormat;
        fv.ahbUsage = s.ahbUsage;
        fv.mappedViaAhbLock = s.lockedViaAhb;
    }

    // Parallel alignment across up to 3 background-priority threads (leaves Cortex-A725 cores free for UI + 60fps GL viewfinder!)
    const size_t alignCount = lockedSlots.size() > 1 ? (lockedSlots.size() - 1) : 0;
    if (alignCount > 0) {
        const size_t numWorkers = std::min<size_t>(3, alignCount);
        std::atomic<size_t> nextTask {1};
        std::vector<std::thread> workers;
        workers.reserve(numWorkers);

        for (size_t t = 0; t < numWorkers; ++t) {
            workers.emplace_back([&]() {
                setpriority(PRIO_PROCESS, 0, 10);
                while (true) {
                    size_t idx = nextTask.fetch_add(1, std::memory_order_relaxed);
                    if (idx >= lockedSlots.size()) break;
                    alignFramePyramidIclkNeon(
                        refCtx,
                        static_cast<const uint16_t*>(lockedSlots[idx].lockedPtr),
                        lockedSlots[idx].rowStridePixels,
                        outBurst.frames[idx].gainMatch,
                        outBurst.frames[idx].flowGrid);
                }
            });
        }
        for (auto& w : workers) {
            if (w.joinable()) w.join();
        }
    }

    auto t1 = std::chrono::steady_clock::now();
    outBurst.alignDurationMs = std::chrono::duration<double, std::milli>(t1 - t0).count();
    outLockedSlots = std::move(lockedSlots);

    __android_log_print(
        ANDROID_LOG_INFO, kLogTag,
        "Finalized Native RAW16 Burst #%llu (%s): recv=%d kept=%d evict=%d align=%.1fms mode=%s ahbFmt=0x%x stride=%d",
        static_cast<unsigned long long>(burstId), nightMode ? "Night" : "Sabre",
        totalRec, outBurst.keptCount, evicted,
        outBurst.alignDurationMs, outBurst.mappingMode.c_str(),
        outBurst.frames[0].ahbFormat, outBurst.frames[0].rowStridePixels);
    return true;
}

NativeVulkanDevelopSummary NativeRawRing::finalizeAndDevelopVulkan(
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
    int outFd) {
    setpriority(PRIO_PROCESS, 0, 10);
    NativeVulkanDevelopSummary summary;

    FinalizedNativeBurst aligned;
    std::vector<RawRingSlot> slots;
    if (!finalizeSabreBurstInternal(lscCols, lscRows, lscRgba, aligned, slots) ||
        aligned.frames.empty() || slots.size() != aligned.frames.size()) {
        summary.errorMsg = "No aligned RAW16 frames available";
        return summary;
    }

    int cfa = 3;
    float whiteLevel = 1023.0f;
    bool hdrPlus = true;
    bool nightMode = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        cfa = cfaPattern_;
        whiteLevel = whiteLevel_;
        hdrPlus = hdrPlusEnhanced_;
        nightMode = isNightMode_;
    }

    summary.refTimestampNs = aligned.refTimestampNs;

    // Phase 4 Zero-Heap DNG Export: pack the sharpest Lucky-Imaging Reference RAW16 frame tightly
    // into caller's DirectByteBuffer BEFORE unlocking the AHardwareBuffer for Mali-G720 import!
    if (outDngRaw16Dst != nullptr && slots[0].lockedPtr != nullptr) {
        const size_t rowBytes = static_cast<size_t>(aligned.width) * 2ULL;
        const size_t totalBytes = rowBytes * static_cast<size_t>(aligned.height);
        const size_t srcStrideBytes = static_cast<size_t>(std::max(aligned.width, slots[0].rowStridePixels)) * 2ULL;
        if (outDngRaw16Capacity >= totalBytes && rowBytes > 0) {
            const auto* srcBase = static_cast<const uint8_t*>(slots[0].lockedPtr);
            if (srcStrideBytes == rowBytes) {
                std::memcpy(outDngRaw16Dst, srcBase, totalBytes);
            } else {
                for (int y = 0; y < aligned.height; ++y) {
                    std::memcpy(
                        outDngRaw16Dst + static_cast<size_t>(y) * rowBytes,
                        srcBase + static_cast<size_t>(y) * srcStrideBytes,
                        rowBytes);
                }
            }
            summary.dngRaw16Written = true;
        }
    }

    // Unlock CPU AHardwareBuffer mappings BEFORE Mali-G720 imports them as VK_FORMAT_R16_UINT!
    // (For plane-fallback slots without AHB lock, keep pointer valid for staging fallback.)
    VkDevelopRequest vkReq;
    vkReq.rawWidth = aligned.width;
    vkReq.rawHeight = aligned.height;
    vkReq.cfaPattern = cfa;
    std::memcpy(vkReq.blackLevel4, blackLevel4, sizeof(vkReq.blackLevel4));
    vkReq.whiteLevel = whiteLevel;
    std::memcpy(vkReq.awbGains, awbGains, sizeof(vkReq.awbGains));
    std::memcpy(vkReq.ccmColumnMajor, ccmColumnMajor, sizeof(vkReq.ccmColumnMajor));
    vkReq.lscCols = lscCols;
    vkReq.lscRows = lscRows;
    vkReq.lscRgba = lscRgba;

    const float maxGain = nightMode ? 6.5f : 4.6f;
    float effectiveGain = std::clamp(
        std::min(std::max(photoRawGain, aligned.aeStats.autoExposureGain), aligned.aeStats.maxHighlightGain),
        0.60f, maxGain);
    vkReq.rawGain = effectiveGain;
    vkReq.blackFloor = aligned.aeStats.blackFloor;
    vkReq.iso = aligned.refIso;
    vkReq.hdrPlusEnhanced = hdrPlus || nightMode;
    vkReq.isNightMode = nightMode;
    vkReq.sensorRotation = sensorRotation;
    vkReq.mirrorX = mirrorX;
    vkReq.zoomRatio = zoomRatio;
    vkReq.upscaleFactor = upscaleFactor;
    vkReq.jpegQuality = 98;
    vkReq.outFd = outFd;
    vkReq.grade = grade;
    vkReq.frames.resize(slots.size());

    for (size_t i = 0; i < slots.size(); ++i) {
        if (slots[i].lockedViaAhb) {
            slots[i].unlockFromCpu();
        }
        auto& dst = vkReq.frames[i];
        dst.ahb = slots[i].ahb;
        dst.cpuFallbackPtr = slots[i].lockedViaPlane ? static_cast<const uint16_t*>(slots[i].lockedPtr) : nullptr;
        dst.rowStridePixels = aligned.frames[i].rowStridePixels;
        std::memcpy(dst.flowGrid, aligned.frames[i].flowGrid, sizeof(dst.flowGrid));
        dst.gainMatch = aligned.frames[i].gainMatch;
        dst.isReference = aligned.frames[i].isReference;
        dst.isShastaDark = aligned.frames[i].isShastaDark;
    }

    VkDevelopOutput vkOut = VulkanComputeEngine::instance().developSabreBurstToJpegFd(vkReq);

    // Immediately return all AImage* DMA-BUF slots back to AImageReader!
    slots.clear();

    summary.ok = vkOut.ok;
    summary.outWidth = vkOut.outWidth;
    summary.outHeight = vkOut.outHeight;
    summary.refIso = aligned.refIso;
    summary.refExposureNs = aligned.refExposureNs;
    summary.hadHighlightBracket = aligned.hadHighlightBracket;
    summary.usedCustomLut = vkOut.usedCustomLut;
    summary.keptFrames = aligned.keptCount;
    summary.zeroCopyAhbFrames = vkOut.zeroCopyAhbFrames;
    summary.alignDurationMs = aligned.alignDurationMs;
    summary.vkDurationMs = vkOut.vkDurationMs;
    summary.jpegDurationMs = vkOut.jpegDurationMs;
    summary.jpegBytes = vkOut.jpegBytes;
    summary.thumbRgba160 = std::move(vkOut.thumbRgba160);
    summary.errorMsg = std::move(vkOut.errorMsg);
    return summary;
}

} // namespace lumapro
