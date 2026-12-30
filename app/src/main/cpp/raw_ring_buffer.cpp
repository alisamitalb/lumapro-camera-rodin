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
        std::clamp(desiredMaxImages, 10, 34),
        28,
        24,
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
        zslSlots_.clear();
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
        zslPreBufferEnabled_ = false;
        onFrameCb_ = nullptr;
        if (reader_ != nullptr) {
            AImageReader_ImageListener empty {};
            AImageReader_setImageListener(reader_, &empty);
        }
        activeSlots_.clear();
        zslSlots_.clear();
        pendingMetaByTs_.clear();
        detachedBursts_.clear();
        inFlightHeldSlots_.store(0, std::memory_order_relaxed);
    }
    // Wait for any in-flight onFrameCb_ invocation to complete before returning
    std::lock_guard<std::mutex> cbLock(callbackMtx_);
}

RawRingInfo NativeRawRing::info() const {
    return info_;
}

void NativeRawRing::setZslPreBuffer(bool enabled, int cfaPattern, int maxSlots) {
    std::lock_guard<std::mutex> lock(mtx_);
    zslPreBufferEnabled_ = enabled;
    zslCfaPattern_ = cfaPattern;
    zslMaxSlots_ = std::clamp(maxSlots, 2, std::max(2, info_.maxPinnedSlots / 2));
    if (!enabled) {
        zslSlots_.clear();
    }
}

int NativeRawRing::getZslBufferedCount() const {
    std::lock_guard<std::mutex> lock(mtx_);
    return static_cast<int>(zslSlots_.size());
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
    int64_t fallbackExpNs,
    bool useZslPreBuffer,
    bool isLongExposure,
    bool isPureZero) {
    std::lock_guard<std::mutex> lock(mtx_);
    if (shutdownRequested_ || !reader_) return false;
    if (burstActive_) return false;

    activeSlots_.clear();

    burstActive_ = true;
    targetCount_ = std::max(1, targetCount);
    usesShasta_ = usesShasta && !isLongExposure && !isPureZero;
    isNightMode_ = isNightMode;
    isLongExposure_ = isLongExposure;
    isPureZero_ = isPureZero;
    cfaPattern_ = cfaPattern;
    blackLevel_ = blackLevel;
    whiteLevel_ = whiteLevel;
    hdrPlusEnhanced_ = hdrPlusEnhanced;
    fallbackIso_ = std::max(50, fallbackIso);
    fallbackExpNs_ = std::max<int64_t>(1L, fallbackExpNs);
    totalReceivedCount_ = 0;
    evictedCount_ = 0;
    activeSlots_.reserve(static_cast<size_t>(info_.maxPinnedSlots));

    // Phase 5B True Zero Shutter Lag (ZSL): immediately promote pre-buffered RAW16 frames
    // captured right BEFORE/AT shutter press straight into activeSlots_ (for JPEG & RAW+DNG!)
    if (useZslPreBuffer && !zslSlots_.empty() && !isLongExposure) {
        const int64_t newestTs = zslSlots_.back().timestampNs;
        const int takeMax = std::min(targetCount_, std::max(1, info_.maxPinnedSlots - inFlightHeldSlots_.load(std::memory_order_relaxed)));
        // Walk from newest backward so we grab the exact shutter-moment frame + immediate predecessors
        std::vector<RawRingSlot> promoted;
        promoted.reserve(static_cast<size_t>(takeMax));
        for (int i = static_cast<int>(zslSlots_.size()) - 1; i >= 0; --i) {
            auto& zs = zslSlots_[i];
            if (static_cast<int>(promoted.size()) < takeMax && (newestTs - zs.timestampNs) < 1'200'000'000LL) {
                if (zs.iso <= 0) zs.iso = fallbackIso_;
                if (zs.exposureNs <= 0) zs.exposureNs = fallbackExpNs_;
                promoted.push_back(std::move(zs));
            } else {
                zs.releaseImage();
            }
        }
        zslSlots_.clear();
        for (auto& p : promoted) {
            activeSlots_.push_back(std::move(p));
        }
        totalReceivedCount_ = static_cast<int>(activeSlots_.size());
    } else {
        zslSlots_.clear();
        pendingMetaByTs_.clear();
    }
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
    if (!burstActive_ && !zslPreBufferEnabled_) return;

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
    for (auto& slot : zslSlots_) {
        if (slot.timestampNs == timestampNs) {
            slot.iso = meta.iso;
            slot.exposureNs = meta.exposureNs;
            slot.metaAttached = true;
            return;
        }
    }
    if (pendingMetaByTs_.size() > 48) {
        pendingMetaByTs_.clear();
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

        // Fast check if burst OR rolling ZSL pre-buffer is active
        bool active = false;
        bool zslActive = false;
        int cfa = 3;
        bool usesShasta = false;
        int targetCount = 0;
        {
            std::lock_guard<std::mutex> lock(mtx_);
            active = burstActive_ && !shutdownRequested_;
            zslActive = !active && zslPreBufferEnabled_ && !shutdownRequested_;
            cfa = active ? cfaPattern_ : zslCfaPattern_;
            usesShasta = usesShasta_;
            targetCount = targetCount_;
        }

        if (!active && !zslActive) {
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
        // then immediately unlock AHardwareBuffer so no CPU lock lingers!
        if (slot.lockForCpu() && slot.lockedPtr != nullptr) {
            slot.sharpness = measureGreenSharpnessNeon(
                static_cast<const uint16_t*>(slot.lockedPtr),
                slot.width, slot.height, slot.rowStridePixels, cfa);
            slot.unlockFromCpu();
        }

        if (zslActive) {
            std::lock_guard<std::mutex> lock(mtx_);
            if (burstActive_ || !zslPreBufferEnabled_ || shutdownRequested_) {
                slot.releaseImage();
                continue;
            }
            auto it = pendingMetaByTs_.find(slot.timestampNs);
            if (it != pendingMetaByTs_.end()) {
                slot.iso = it->second.iso;
                slot.exposureNs = it->second.exposureNs;
                slot.metaAttached = true;
                pendingMetaByTs_.erase(it);
            }
            const int heldInFlight = inFlightHeldSlots_.load(std::memory_order_relaxed);
            const int allowedZsl = std::clamp(zslMaxSlots_, 2, std::max(2, info_.maxPinnedSlots - heldInFlight - 3));
            while (static_cast<int>(zslSlots_.size()) >= allowedZsl && !zslSlots_.empty()) {
                zslSlots_.front().releaseImage();
                zslSlots_.erase(zslSlots_.begin());
            }
            zslSlots_.push_back(std::move(slot));
            continue;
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

            // Online Lucky-Imaging Eviction: keep BufferQueue >= 2 free slots at ALL times
            const int heldInFlight = inFlightHeldSlots_.load(std::memory_order_relaxed);
            const int allowedActive = std::max(3, info_.maxPinnedSlots - heldInFlight);

            if (static_cast<int>(activeSlots_.size()) < allowedActive) {
                activeSlots_.push_back(std::move(slot));
            } else {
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

uint64_t NativeRawRing::detachActiveBurst() {
    std::lock_guard<std::mutex> lock(mtx_);
    burstActive_ = false;
    if (activeSlots_.empty()) {
        pendingMetaByTs_.clear();
        return 0ULL;
    }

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

    auto detached = std::make_unique<DetachedBurst>();
    detached->burstId = gGlobalBurstIdCounter.fetch_add(1, std::memory_order_relaxed);
    detached->cfaPattern = cfaPattern_;
    detached->blackLevel = blackLevel_;
    detached->whiteLevel = whiteLevel_;
    detached->hdrPlusEnhanced = hdrPlusEnhanced_;
    detached->isNightMode = isNightMode_;
    detached->isLongExposure = isLongExposure_;
    detached->isPureZero = isPureZero_;
    detached->fallbackIso = fallbackIso_;
    detached->fallbackExpNs = fallbackExpNs_;
    detached->totalReceived = totalReceivedCount_;
    detached->evictedCount = evictedCount_;
    detached->slots = std::move(activeSlots_);
    activeSlots_.clear();
    totalReceivedCount_ = 0;
    evictedCount_ = 0;

    const int pinnedNow = static_cast<int>(detached->slots.size());
    inFlightHeldSlots_.fetch_add(pinnedNow, std::memory_order_relaxed);
    const uint64_t id = detached->burstId;
    detachedBursts_.emplace(id, std::move(detached));
    return id;
}

void NativeRawRing::discardDetachedBurst(uint64_t burstId) {
    std::unique_ptr<DetachedBurst> doomed;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        auto it = detachedBursts_.find(burstId);
        if (it == detachedBursts_.end()) return;
        doomed = std::move(it->second);
        detachedBursts_.erase(it);
    }
    if (doomed) {
        const int n = static_cast<int>(doomed->slots.size());
        doomed->slots.clear();
        inFlightHeldSlots_.fetch_sub(n, std::memory_order_relaxed);
    }
}

bool NativeRawRing::alignDetachedBurstInternal(
    DetachedBurst& burst,
    int lscCols,
    int lscRows,
    const float* lscRgba,
    FinalizedNativeBurst& outBurst,
    std::vector<RawRingSlot>& outLockedSlots) {
    std::vector<RawRingSlot> slots = std::move(burst.slots);
    burst.slots.clear();
    if (slots.empty()) return false;

    const int cfa = burst.cfaPattern;
    const float blk = burst.blackLevel;
    const float wht = burst.whiteLevel;
    const bool hdrPlus = burst.hdrPlusEnhanced;
    const bool nightMode = burst.isNightMode;
    const int fallbackIso = burst.fallbackIso;
    const int64_t fallbackExpNs = burst.fallbackExpNs;
    const int totalRec = burst.totalReceived;
    int evicted = burst.evictedCount;
    const uint64_t burstId = burst.burstId;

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
    if (burst.isLongExposure) {
        // Long Exposure keeps 100% of frames for continuous smooth motion trails!
        std::fill(keep.begin(), keep.end(), true);
    } else if (burst.isPureZero) {
        // Pure Zero keeps strictly the single sharpest Reference frame (zero multi-frame merge!)
    } else {
        const double sharpCutoff = bestSharp * (nightMode ? 0.78 : 0.83);
        const size_t minNormalKeep = std::max<size_t>(
            nightMode ? 8U : 7U,
            (normalIndices.size() * 3U) / 4U);
        for (size_t rank = 0; rank < normalIndices.size(); ++rank) {
            int idx = normalIndices[rank];
            if (rank < minNormalKeep || slots[idx].sharpness >= sharpCutoff) {
                keep[idx] = true;
            }
        }
        for (size_t i = 0; i < slots.size(); ++i) {
            if (slots[i].forceShastaDark) keep[i] = true;
        }
    }

    // Separate kept slots (Reference first, then normal frames, then up to 2 Shasta dark frames last)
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
    if (!shastaIndices.empty()) {
        // Keep up to 2 underexposed Shasta highlight brackets for cleaner HDR+ Enhanced skies!
        const size_t keepShastaFrom = (shastaIndices.size() > 2U) ? (shastaIndices.size() - 2U) : 0U;
        for (size_t k = 0; k < keepShastaFrom; ++k) {
            slots[shastaIndices[k]].releaseImage();
            ++evicted;
        }
        for (size_t k = keepShastaFrom; k < shastaIndices.size(); ++k) {
            keptSlots.push_back(std::move(slots[shastaIndices[k]]));
        }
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
        const bool isDark = !burst.isLongExposure && (s.forceShastaDark || (curEv < refEv * 0.62));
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

    // Parallel ARMv9 NEON alignment across up to 4 performance-core threads (nice -4, strictly below UI/GL -8)
    const size_t alignCount = lockedSlots.size() > 1 ? (lockedSlots.size() - 1) : 0;
    if (alignCount > 0) {
        const size_t numWorkers = std::min<size_t>(4, alignCount);
        std::atomic<size_t> nextTask {1};
        std::vector<std::thread> workers;
        workers.reserve(numWorkers);

        for (size_t t = 0; t < numWorkers; ++t) {
            workers.emplace_back([&]() {
                setpriority(PRIO_PROCESS, 0, -4);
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
        static_cast<unsigned long long>(burstId),
        burst.isLongExposure ? "LongExp" : (burst.isPureZero ? "PureZero" : (nightMode ? "Night" : "Sabre")),
        totalRec, outBurst.keptCount, evicted,
        outBurst.alignDurationMs, outBurst.mappingMode.c_str(),
        outBurst.frames[0].ahbFormat, outBurst.frames[0].rowStridePixels);
    return true;
}

namespace {

/**
 * Phase 5B Multi-Frame Aligned 16-bit Bayer Linear DNG Merger (4-thread background-priority):
 * Preserves exact 2x2 Bayer CFA phase (snapping IC-LK tile shifts to even pixel offsets) and
 * merges N aligned RAW16 frames using noise-adaptive Wiener shrinkage (or equal-weight averaging
 * in Long Exposure mode) so Lightroom/RawTherapee receive massive shadow cleanliness & DR!
 */
void mergeMultiFrameBayerDng(
    const FinalizedNativeBurst& aligned,
    const std::vector<RawRingSlot>& slots,
    const float blackLevel4[4],
    float whiteLevel,
    bool isLongExposure,
    uint16_t* dstRaw16) {
    const int w = aligned.width;
    const int h = aligned.height;
    const size_t nFrames = slots.size();
    if (w <= 0 || h <= 0 || nFrames < 2 || !dstRaw16) return;

    const auto* refPtr = static_cast<const uint16_t*>(slots[0].lockedPtr);
    const int refStride = std::max(w, slots[0].rowStridePixels);
    if (!refPtr) return;

    // Collect valid aligned non-Shasta partner frames (or Shasta frames for bright highlight recovery!)
    struct SrcFrame {
        const uint16_t* ptr;
        int stride;
        float gainMatch;
        bool isShasta;
        int tileDx[kAlignTileCount];
        int tileDy[kAlignTileCount];
    };
    std::vector<SrcFrame> srcs;
    srcs.reserve(nFrames - 1);
    for (size_t i = 1; i < nFrames; ++i) {
        if (!slots[i].lockedPtr) continue;
        SrcFrame sf {};
        sf.ptr = static_cast<const uint16_t*>(slots[i].lockedPtr);
        sf.stride = std::max(w, slots[i].rowStridePixels);
        sf.gainMatch = aligned.frames[i].gainMatch;
        sf.isShasta = aligned.frames[i].isShastaDark;
        for (int t = 0; t < kAlignTileCount; ++t) {
            // Snap to even 2-pixel Bayer shift so R always merges with R, G with G, B with B!
            int dx = static_cast<int>(std::lrintf(aligned.frames[i].flowGrid[t * 2 + 0] * 0.5f)) * 2;
            int dy = static_cast<int>(std::lrintf(aligned.frames[i].flowGrid[t * 2 + 1] * 0.5f)) * 2;
            sf.tileDx[t] = dx;
            sf.tileDy[t] = dy;
        }
        srcs.push_back(sf);
    }
    if (srcs.empty()) return;

    // Sensor noise estimate in raw ADU units
    const float maxRange = std::max(1.0f, whiteLevel - blackLevel4[0]);
    const float isoFactor = std::sqrt(std::max(50.0f, static_cast<float>(aligned.refIso)) / 100.0f);
    const float baseSigmaAdu = std::max(4.0f, maxRange * 0.0085f * isoFactor);
    const float shotScaleAdu = std::max(0.25f, std::sqrt(maxRange * 0.0012f) * isoFactor);

    auto processRows = [&](int yStart, int yEnd) {
        setpriority(PRIO_PROCESS, 0, 10);
        for (int y = yStart; y < yEnd; ++y) {
            const int ty = std::clamp((y * kAlignTilesY) / h, 0, kAlignTilesY - 1);
            const uint16_t* refRow = refPtr + static_cast<size_t>(y) * refStride;
            uint16_t* dstRow = dstRaw16 + static_cast<size_t>(y) * w;
            const int yParity = (y & 1) << 1;

            for (int x = 0; x < w; ++x) {
                const int tx = std::clamp((x * kAlignTilesX) / w, 0, kAlignTilesX - 1);
                const int tileIdx = ty * kAlignTilesX + tx;
                const float bl = blackLevel4[yParity | (x & 1)];
                const float refRaw = static_cast<float>(refRow[x]);
                const float refLin = std::max(0.0f, refRaw - bl);
                const float sig = baseSigmaAdu + shotScaleAdu * std::sqrt(refLin);
                const float s2 = sig * sig;
                const float cutoff = sig * 4.0f;

                float acc = refLin;
                float wSum = 1.0f;

                for (const auto& sf : srcs) {
                    int sx = x + sf.tileDx[tileIdx];
                    int sy = y + sf.tileDy[tileIdx];
                    if (sx < 0 || sx >= w || sy < 0 || sy >= h) continue;

                    float rawK = static_cast<float>(sf.ptr[static_cast<size_t>(sy) * sf.stride + sx]);
                    float linK = std::max(0.0f, rawK - bl) * sf.gainMatch;

                    float wf = 0.0f;
                    if (isLongExposure) {
                        wf = 1.0f;
                    } else if (sf.isShasta) {
                        // Only let underexposed Shasta dark frame reinforce near-clipped highlights
                        if (refRaw >= whiteLevel * 0.88f) {
                            wf = 2.0f;
                        }
                    } else {
                        float diff = std::abs(linK - refLin);
                        if (diff < cutoff) {
                            float d2 = diff * diff;
                            float excess = std::max(0.0f, d2 - 1.5f * s2);
                            wf = 1.0f / (1.0f + excess / (2.0f * s2));
                        }
                    }
                    acc += linK * wf;
                    wSum += wf;
                }

                float merged = bl + (acc / wSum);
                int outInt = static_cast<int>(std::lrintf(std::clamp(merged, 0.0f, whiteLevel)));
                dstRow[x] = static_cast<uint16_t>(outInt);
            }
        }
    };

    constexpr int kThreads = 4;
    std::thread workers[kThreads - 1];
    const int chunk = (h + kThreads - 1) / kThreads;
    for (int t = 0; t < kThreads - 1; ++t) {
        int ys = t * chunk;
        int ye = std::min(h, ys + chunk);
        workers[t] = std::thread(processRows, ys, ye);
    }
    processRows((kThreads - 1) * chunk, h);
    for (int t = 0; t < kThreads - 1; ++t) {
        if (workers[t].joinable()) workers[t].join();
    }
}

} // namespace

NativeVulkanDevelopSummary NativeRawRing::developDetachedBurstVulkan(
    uint64_t burstId,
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
    bool mergedMultiFrameDng,
    bool ultraHdrEnabled,
    const JpegExifInfo* exif,
    int outFd) {
    // Burst NEON alignment on performance cores (-4), then immediately demote to efficiency cores (+10)
    setpriority(PRIO_PROCESS, 0, -4);
    NativeVulkanDevelopSummary summary;

    std::unique_ptr<DetachedBurst> burst;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        auto it = detachedBursts_.find(burstId);
        if (it == detachedBursts_.end()) {
            setpriority(PRIO_PROCESS, 0, 10);
            summary.errorMsg = "Detached RAW16 burst not found";
            return summary;
        }
        burst = std::move(it->second);
        detachedBursts_.erase(it);
    }

    const int initialPinnedSlots = static_cast<int>(burst->slots.size());
    struct HeldSlotReleaseGuard {
        std::atomic<int>& counter;
        int remaining;
        void releaseEarly(int count) {
            if (count <= 0) return;
            int dec = std::min(count, remaining);
            remaining -= dec;
            counter.fetch_sub(dec, std::memory_order_relaxed);
        }
        ~HeldSlotReleaseGuard() {
            if (remaining > 0) {
                counter.fetch_sub(remaining, std::memory_order_relaxed);
            }
        }
    } slotGuard {inFlightHeldSlots_, initialPinnedSlots};

    const int cfa = burst->cfaPattern;
    const float whiteLevel = burst->whiteLevel;
    const bool hdrPlus = burst->hdrPlusEnhanced;
    const bool nightMode = burst->isNightMode;
    const bool isLongExposure = burst->isLongExposure;
    const bool isPureZero = burst->isPureZero;

    FinalizedNativeBurst aligned;
    std::vector<RawRingSlot> slots;
    const bool alignedOk = alignDetachedBurstInternal(*burst, lscCols, lscRows, lscRgba, aligned, slots);

    // Immediately demote to efficiency cores for DNG merge, Vulkan Queue 1 LowPrio submit, JPEG & flash I/O
    setpriority(PRIO_PROCESS, 0, 10);

    if (!alignedOk || aligned.frames.empty() || slots.size() != aligned.frames.size()) {
        slots.clear();
        summary.errorMsg = "No aligned RAW16 frames available";
        return summary;
    }

    const int keptNow = static_cast<int>(slots.size());
    if (initialPinnedSlots > keptNow) {
        slotGuard.releaseEarly(initialPinnedSlots - keptNow);
    }

    summary.refTimestampNs = aligned.refTimestampNs;

    // Phase 5B DNG Export: Multi-Frame Merged 16-bit Bayer Linear DNG (4-thread Wiener merge)
    // OR Single-Frame Pure Reference DNG (when Pure Zero or user selects Single DNG)!
    if (outDngRaw16Dst != nullptr && slots[0].lockedPtr != nullptr) {
        const size_t rowBytes = static_cast<size_t>(aligned.width) * 2ULL;
        const size_t totalBytes = rowBytes * static_cast<size_t>(aligned.height);
        if (outDngRaw16Capacity >= totalBytes && rowBytes > 0) {
            if (mergedMultiFrameDng && !isPureZero && slots.size() >= 2) {
                mergeMultiFrameBayerDng(
                    aligned, slots, blackLevel4, whiteLevel, isLongExposure,
                    reinterpret_cast<uint16_t*>(outDngRaw16Dst));
                summary.dngRaw16Written = true;
                summary.mergedDngWritten = true;
            } else {
                const size_t srcStrideBytes = static_cast<size_t>(std::max(aligned.width, slots[0].rowStridePixels)) * 2ULL;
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
                summary.mergedDngWritten = false;
            }
        }
    }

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
    float effectiveGain;
    if (grade.evBiasGainMul < 0.0f) {
        // Manual ISO / Shutter mode: honor sensor's actual captured exposure directly
        // instead of letting Green Auto-Exposure undo the user's manual ISO/shutter choice!
        effectiveGain = std::clamp(photoRawGain, 0.35f, maxGain);
    } else {
        const float evBias = std::clamp(grade.evBiasGainMul, 0.25f, 4.0f);
        const float baseAe = std::min(std::max(photoRawGain, aligned.aeStats.autoExposureGain), aligned.aeStats.maxHighlightGain);
        // When user deliberately dials EV != 0, apply the EV multiplier cleanly without clamping it back to 0 EV!
        const float evCeil = aligned.aeStats.maxHighlightGain * std::max(1.0f, evBias);
        effectiveGain = std::clamp(std::min(baseAe * evBias, evCeil), 0.25f, maxGain);
    }
    vkReq.rawGain = effectiveGain;
    vkReq.blackFloor = aligned.aeStats.blackFloor;
    vkReq.iso = aligned.refIso;
    vkReq.hdrPlusEnhanced = (hdrPlus || nightMode) && !isPureZero;
    vkReq.isNightMode = nightMode;
    vkReq.isLongExposure = isLongExposure;
    vkReq.isPureZero = isPureZero;
    vkReq.ultraHdrEnabled = ultraHdrEnabled && !isPureZero;
    vkReq.sensorRotation = sensorRotation;
    vkReq.mirrorX = mirrorX;
    vkReq.zoomRatio = zoomRatio;
    vkReq.upscaleFactor = isPureZero ? 1.0f : upscaleFactor;
    vkReq.jpegQuality = 98;
    vkReq.outFd = outFd;
    vkReq.grade = grade;
    if (exif != nullptr) {
        vkReq.hasExif = true;
        vkReq.exif = *exif;
        vkReq.exif.iso = aligned.refIso;
        vkReq.exif.exposureNs = aligned.refExposureNs;
    }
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

    slots.clear();

    summary.ok = vkOut.ok;
    summary.outWidth = vkOut.outWidth;
    summary.outHeight = vkOut.outHeight;
    summary.refIso = aligned.refIso;
    summary.refExposureNs = aligned.refExposureNs;
    summary.hadHighlightBracket = aligned.hadHighlightBracket;
    summary.usedCustomLut = vkOut.usedCustomLut;
    summary.wroteUltraHdr = vkOut.wroteUltraHdr;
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
    bool mergedMultiFrameDng,
    bool ultraHdrEnabled,
    const JpegExifInfo* exif,
    int outFd) {
    uint64_t burstId = detachActiveBurst();
    if (burstId == 0ULL) {
        NativeVulkanDevelopSummary empty;
        empty.errorMsg = "No captured RAW16 frames available";
        return empty;
    }
    return developDetachedBurstVulkan(
        burstId, blackLevel4, awbGains, ccmColumnMajor,
        lscCols, lscRows, lscRgba, photoRawGain, sensorRotation,
        mirrorX, zoomRatio, upscaleFactor, grade,
        outDngRaw16Dst, outDngRaw16Capacity, mergedMultiFrameDng, ultraHdrEnabled, exif, outFd);
}

} // namespace lumapro
