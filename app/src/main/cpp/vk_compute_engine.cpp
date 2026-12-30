#include "vk_compute_engine.h"
#include "jpeg_encoder.h"

#include <android/log.h>
#include <sys/resource.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <thread>

// Embedded SPIR-V compute shaders compiled offline by NDK glslc via CMakeLists.txt
namespace {
constexpr uint32_t kSpvRefDemosaic[] =
#include "01_ref_demosaic.spv.h"
;
constexpr uint32_t kSpvSabreAccum[] =
#include "02_sabre_bayer_accum.spv.h"
;
constexpr uint32_t kSpvHdrResolve[] =
#include "03_hdr_resolve_grade.spv.h"
;
constexpr uint32_t kSpvChromaFinish[] =
#include "04_chroma_psf_finish.spv.h"
;
} // namespace

namespace lumapro {

namespace {

constexpr const char* kVkTag = "LumaProVkCompute";
constexpr int kThumbSize = 160;
constexpr int kBaseStripH = 256;
constexpr int kStripHalo = 24;

// Push constant / std140 UBO layouts (strictly byte-matched to shaders/*.comp)
struct DemosaicPushConsts {
    int32_t rawSize[2];
    int32_t lscSize[2];
    float blackLevel4[4];
    float awbAndWhite[4];
    int32_t cfaPattern;
    int32_t pad[3];
};

struct alignas(16) AccumUboData {
    int32_t dims[4];        // rawW, rawH, outW, outH
    int32_t stripInfo[4];   // renderY0, renderH, lscW, lscH
    int32_t flags[4];       // cfaPattern, sensorRotation, mirrorX, passMode
    float blackLevel4[4];
    float awbAndWhite[4];   // awbGains.xyz, whiteLevel
    float cropAndGain[4];   // cropScale.xy, gainMatch, scaleFactor
    float noiseParams[4];   // baseNoiseSigma, shotNoiseScale, 0, 0
    float flowPairs[160];   // 80 vec2 packed as 40 vec4
};

struct alignas(16) ResolveUboData {
    int32_t dims[4];          // rawW, rawH, outW, outH
    int32_t stripInfo[4];     // renderY0, renderH, sensorRotation, mirrorX
    float cropAndGain[4];     // cropScale.xy, rawGain, blackFloor
    float ccmCol0[4];
    float ccmCol1[4];
    float ccmCol2[4];
    int32_t gradeFlags[4];    // presetId, skinGuard, applyCustomLut (0/1), lutSize (>=2)
    float gradeA[4];          // presetIntensity, tone, warmth, contrast
    float gradeB[4];          // saturation, vibrance, shadows, highlights
    float gradeC[4];          // grain, vignette, timeSeed, lutIntensity
    int32_t presetLutInfo[4]; // applyPresetLut (0/1), presetLutSize (>=2), pureZero (0/1), ultraHdr (0/1)
    float gradeD[4];          // styleTone, styleColor, halation, aspectRatio
};

struct FinishPushConsts {
    int32_t stripDims[4];   // outW, renderH, padTop, yOutH
    float paramsA[4];       // scaleFactor, chromaStrength, lumaDenoise, sabreSharp
    float paramsB[4];       // noiseFloor, hdrPlusStrength, isNightMode, halationStrength
    float paramsC[4];       // skinSmoothFallback (0..1), 0, 0, 0
};

// Exact Sony LYT-600 calibrated shot + read noise model from rodin XydriCamX V3.0 XML
double estimateXydriNoiseSigma(int iso, double lumaLinear) {
    double gain = std::max(50.0, static_cast<double>(iso)) * 0.85;
    double s = std::max(1e-7, 4.9889366e-7 * gain + 1.0785347e-5);
    double o = std::max(1e-9, 1.9878738e-12 * gain * gain + 8.484603e-8);
    return std::sqrt(s * std::clamp(lumaLinear, 0.0, 1.0) + o);
}

bool hasDevExt(const std::vector<VkExtensionProperties>& exts, const char* name) {
    for (const auto& e : exts) {
        if (std::strcmp(e.extensionName, name) == 0) return true;
    }
    return false;
}

inline uint32_t divUp(int n, int d) {
    return static_cast<uint32_t>((n + d - 1) / d);
}

void accumulateThumbnailStrip(
    const uint8_t* stripRgba,
    int outW,
    int outH,
    int yOutStart,
    int yOutH,
    uint8_t* thumbRgba160) {
    for (int ty = 0; ty < kThumbSize; ++ty) {
        int srcY = static_cast<int>((static_cast<int64_t>(ty) * outH + outH / 2) / kThumbSize);
        srcY = std::clamp(srcY, 0, outH - 1);
        if (srcY < yOutStart || srcY >= yOutStart + yOutH) continue;
        const uint8_t* srcRow = stripRgba + static_cast<size_t>(srcY - yOutStart) * static_cast<size_t>(outW) * 4;
        uint8_t* dstRow = thumbRgba160 + static_cast<size_t>(ty) * kThumbSize * 4;
        for (int tx = 0; tx < kThumbSize; ++tx) {
            int srcX = static_cast<int>((static_cast<int64_t>(tx) * outW + outW / 2) / kThumbSize);
            srcX = std::clamp(srcX, 0, outW - 1);
            const uint8_t* sp = srcRow + static_cast<size_t>(srcX) * 4;
            uint8_t* dp = dstRow + static_cast<size_t>(tx) * 4;
            dp[0] = sp[0];
            dp[1] = sp[1];
            dp[2] = sp[2];
            dp[3] = 255;
        }
    }
}

void accumulateGainmapStrip(
    const uint8_t* stripRgba,
    int outW,
    int outH,
    int yOutStart,
    int yOutH,
    uint8_t* gainmapY,
    int gmW,
    int gmH) {
    if (!gainmapY || gmW <= 0 || gmH <= 0) return;
    for (int gy = 0; gy < gmH; ++gy) {
        int srcY0 = static_cast<int>((static_cast<int64_t>(gy) * outH) / gmH);
        int srcY1 = std::min(outH - 1, srcY0 + 2);
        if (srcY0 < yOutStart || srcY0 >= yOutStart + yOutH) continue;
        int ly0 = srcY0 - yOutStart;
        int ly1 = std::min(yOutH - 1, std::max(0, srcY1 - yOutStart));
        const uint8_t* r0 = stripRgba + static_cast<size_t>(ly0) * static_cast<size_t>(outW) * 4;
        const uint8_t* r1 = stripRgba + static_cast<size_t>(ly1) * static_cast<size_t>(outW) * 4;
        uint8_t* dstRow = gainmapY + static_cast<size_t>(gy) * static_cast<size_t>(gmW);
        for (int gx = 0; gx < gmW; ++gx) {
            int sx0 = static_cast<int>((static_cast<int64_t>(gx) * outW) / gmW);
            int sx1 = std::min(outW - 1, sx0 + 2);
            uint32_t avg = (static_cast<uint32_t>(r0[sx0 * 4 + 3]) +
                            static_cast<uint32_t>(r0[sx1 * 4 + 3]) +
                            static_cast<uint32_t>(r1[sx0 * 4 + 3]) +
                            static_cast<uint32_t>(r1[sx1 * 4 + 3]) + 2U) >> 2;
            dstRow[gx] = static_cast<uint8_t>(avg);
        }
    }
}

} // namespace

VulkanComputeEngine& VulkanComputeEngine::instance() {
    static VulkanComputeEngine eng;
    return eng;
}

VulkanComputeEngine::~VulkanComputeEngine() {
    std::lock_guard<std::mutex> lock(mtx_);
    destroyUnlocked();
}

bool VulkanComputeEngine::ensureInitialized() {
    std::lock_guard<std::mutex> lock(mtx_);
    if (initAttempted_) return ready_;
    initAttempted_ = true;
    ready_ = initUnlocked();
    return ready_;
}

bool VulkanComputeEngine::isAvailable() {
    return ensureInitialized();
}

std::string VulkanComputeEngine::deviceSummary() {
    std::lock_guard<std::mutex> lock(mtx_);
    if (!initAttempted_) {
        initAttempted_ = true;
        ready_ = initUnlocked();
    }
    if (!ready_) return "VulkanCompute: OFF (" + initError_ + ")";
    return "VulkanCompute: READY (" + deviceName_ +
           ", Q" + std::to_string(computeQueueIndex_) + "/" + std::to_string(computeQueueCount_) +
           (usingLowGlobalPriority_ ? " LowPrio" : "") +
           ", AHB=" + (hasExternalAhb_ ? "ZeroCopy" : "Staged") + ", 3DLUT=Dual+UHDR)";
}

void VulkanComputeEngine::setCustomLut3D(int size, const uint8_t* rgbBytes, size_t rgbByteCount) {
    std::lock_guard<std::mutex> lock(mtx_);
    const size_t expectedRgb = (size >= 2 && size <= 65)
        ? (static_cast<size_t>(size) * static_cast<size_t>(size) * static_cast<size_t>(size) * 3ULL)
        : 0ULL;
    if (expectedRgb > 0 && rgbBytes != nullptr && rgbByteCount >= expectedRgb) {
        const size_t texels = static_cast<size_t>(size) * static_cast<size_t>(size) * static_cast<size_t>(size);
        pendingLutRgba_.resize(texels * 4ULL);
        for (size_t i = 0; i < texels; ++i) {
            pendingLutRgba_[i * 4 + 0] = rgbBytes[i * 3 + 0];
            pendingLutRgba_[i * 4 + 1] = rgbBytes[i * 3 + 1];
            pendingLutRgba_[i * 4 + 2] = rgbBytes[i * 3 + 2];
            pendingLutRgba_[i * 4 + 3] = 255;
        }
        pendingLutSize_ = size;
        hasCustomLut_ = true;
        lutDirty_ = true;
        __android_log_print(ANDROID_LOG_INFO, kVkTag, "Staged custom 3D .cube LUT (%dx%dx%d) for Vulkan Compute", size, size, size);
    } else {
        pendingLutRgba_.clear();
        pendingLutSize_ = 0;
        hasCustomLut_ = false;
        lutDirty_ = true;
    }
    if (ready_) {
        syncCustomLut3DUnlocked();
    }
}

bool VulkanComputeEngine::hasCustomLut() {
    std::lock_guard<std::mutex> lock(mtx_);
    return hasCustomLut_ && pendingLutSize_ >= 2;
}

void VulkanComputeEngine::setPresetLut3D(int size, const uint8_t* rgbBytes, size_t rgbByteCount) {
    std::lock_guard<std::mutex> lock(mtx_);
    const size_t expectedRgb = (size >= 2 && size <= 65)
        ? (static_cast<size_t>(size) * static_cast<size_t>(size) * static_cast<size_t>(size) * 3ULL)
        : 0ULL;
    if (expectedRgb > 0 && rgbBytes != nullptr && rgbByteCount >= expectedRgb) {
        const size_t texels = static_cast<size_t>(size) * static_cast<size_t>(size) * static_cast<size_t>(size);
        pendingPresetLutRgba_.resize(texels * 4ULL);
        for (size_t i = 0; i < texels; ++i) {
            pendingPresetLutRgba_[i * 4 + 0] = rgbBytes[i * 3 + 0];
            pendingPresetLutRgba_[i * 4 + 1] = rgbBytes[i * 3 + 1];
            pendingPresetLutRgba_[i * 4 + 2] = rgbBytes[i * 3 + 2];
            pendingPresetLutRgba_[i * 4 + 3] = 255;
        }
        pendingPresetLutSize_ = size;
        hasPresetLut_ = true;
        presetLutDirty_ = true;
    } else {
        pendingPresetLutRgba_.clear();
        pendingPresetLutSize_ = 0;
        hasPresetLut_ = false;
        presetLutDirty_ = true;
    }
    if (ready_) {
        syncPresetLut3DUnlocked();
    }
}

bool VulkanComputeEngine::hasPresetLut() {
    std::lock_guard<std::mutex> lock(mtx_);
    return hasPresetLut_ && pendingPresetLutSize_ >= 2;
}

bool VulkanComputeEngine::initUnlocked() {
    uint32_t instVer = VK_API_VERSION_1_0;
    auto pfnEnum = reinterpret_cast<PFN_vkEnumerateInstanceVersion>(
        vkGetInstanceProcAddr(nullptr, "vkEnumerateInstanceVersion"));
    if (pfnEnum) pfnEnum(&instVer);

    VkApplicationInfo appInfo {};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "LumaProVulkanCompute";
    appInfo.applicationVersion = VK_MAKE_API_VERSION(0, 15, 0, 0);
    appInfo.pEngineName = "LumaProVkEngine";
    appInfo.engineVersion = VK_MAKE_API_VERSION(0, 5, 0, 0);
    appInfo.apiVersion = (instVer >= VK_API_VERSION_1_1) ? VK_API_VERSION_1_1 : VK_API_VERSION_1_0;

    VkInstanceCreateInfo ici {};
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &appInfo;

    VkResult res = vkCreateInstance(&ici, nullptr, &vkInstance_);
    if (res != VK_SUCCESS || vkInstance_ == VK_NULL_HANDLE) {
        initError_ = "vkCreateInstance rc=" + std::to_string(static_cast<int>(res));
        return false;
    }

    uint32_t devCount = 0;
    vkEnumeratePhysicalDevices(vkInstance_, &devCount, nullptr);
    if (devCount == 0) {
        initError_ = "No Vulkan physical device";
        destroyUnlocked();
        return false;
    }
    std::vector<VkPhysicalDevice> devs(devCount);
    vkEnumeratePhysicalDevices(vkInstance_, &devCount, devs.data());

    physDevice_ = devs[0];
    for (VkPhysicalDevice d : devs) {
        VkPhysicalDeviceProperties p {};
        vkGetPhysicalDeviceProperties(d, &p);
        if (p.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU ||
            p.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
            physDevice_ = d;
            break;
        }
    }

    VkPhysicalDeviceProperties props {};
    vkGetPhysicalDeviceProperties(physDevice_, &props);
    deviceName_ = props.deviceName;
    vkGetPhysicalDeviceMemoryProperties(physDevice_, &memProps_);

    uint32_t qfCount = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(physDevice_, &qfCount, nullptr);
    std::vector<VkQueueFamilyProperties> qfs(qfCount);
    vkGetPhysicalDeviceQueueFamilyProperties(physDevice_, &qfCount, qfs.data());
    int32_t chosenQf = -1;
    for (uint32_t i = 0; i < qfCount; ++i) {
        if ((qfs[i].queueFlags & VK_QUEUE_COMPUTE_BIT) != 0) {
            chosenQf = static_cast<int32_t>(i);
            break;
        }
    }
    if (chosenQf < 0) {
        initError_ = "No compute queue family";
        destroyUnlocked();
        return false;
    }
    computeQueueFamily_ = static_cast<uint32_t>(chosenQf);
    const uint32_t availQueues = std::max<uint32_t>(1u, qfs[chosenQf].queueCount);

    uint32_t extCount = 0;
    vkEnumerateDeviceExtensionProperties(physDevice_, nullptr, &extCount, nullptr);
    std::vector<VkExtensionProperties> exts(extCount);
    vkEnumerateDeviceExtensionProperties(physDevice_, nullptr, &extCount, exts.data());

    hasExternalAhb_ = hasDevExt(exts, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME);
    hasQueueFamilyForeign_ = hasDevExt(exts, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME);

    std::vector<const char*> baseExts;
    if (hasExternalAhb_) {
        baseExts.push_back(VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME);
        if (hasDevExt(exts, VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME)) {
            baseExts.push_back(VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME);
        }
        if (hasDevExt(exts, VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME)) {
            baseExts.push_back(VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME);
        }
        if (hasDevExt(exts, VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME)) {
            baseExts.push_back(VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME);
        }
        if (hasQueueFamilyForeign_) {
            baseExts.push_back(VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME);
        }
        if (hasDevExt(exts, VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME)) {
            baseExts.push_back(VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME);
        }
    }

    const bool hasKhrGlobalPrio = hasDevExt(exts, VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME);
    const bool hasExtGlobalPrio = !hasKhrGlobalPrio && hasDevExt(exts, VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME);
    const char* globalPrioExtName = hasKhrGlobalPrio
        ? VK_KHR_GLOBAL_PRIORITY_EXTENSION_NAME
        : (hasExtGlobalPrio ? VK_EXT_GLOBAL_PRIORITY_EXTENSION_NAME : nullptr);

    // 4-tier safe device creation for Mali-G720 MC7 (ro.hwui.use_vulkan=true, queueFamily=0 count=2):
    // Prefer Queue #1 (separate from HWUI queue #0) with VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR,
    // gracefully falling back to Q1 without global priority, then Q0+LowPrio, then plain Q0.
    auto tryCreate = [&](uint32_t qCount, bool enableGlobalLowPrio) -> VkResult {
        std::vector<const char*> attemptExts = baseExts;
        if (enableGlobalLowPrio && globalPrioExtName != nullptr) {
            attemptExts.push_back(globalPrioExtName);
        }
        const float dualPrios[2] = {0.5f, 0.0f};
        const float singlePrio[1] = {0.0f};

        VkDeviceQueueGlobalPriorityCreateInfoKHR globalPrioInfo {};
        globalPrioInfo.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_GLOBAL_PRIORITY_CREATE_INFO_KHR;
        globalPrioInfo.globalPriority = VK_QUEUE_GLOBAL_PRIORITY_LOW_KHR;

        VkDeviceQueueCreateInfo qci {};
        qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qci.pNext = (enableGlobalLowPrio && globalPrioExtName != nullptr) ? &globalPrioInfo : nullptr;
        qci.queueFamilyIndex = computeQueueFamily_;
        qci.queueCount = qCount;
        qci.pQueuePriorities = (qCount >= 2u) ? dualPrios : singlePrio;

        VkDeviceCreateInfo dci {};
        dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        dci.queueCreateInfoCount = 1;
        dci.pQueueCreateInfos = &qci;
        dci.enabledExtensionCount = static_cast<uint32_t>(attemptExts.size());
        dci.ppEnabledExtensionNames = attemptExts.data();

        VkDevice created = VK_NULL_HANDLE;
        VkResult r = vkCreateDevice(physDevice_, &dci, nullptr, &created);
        if (r == VK_SUCCESS && created != VK_NULL_HANDLE) {
            device_ = created;
            computeQueueCount_ = qCount;
            computeQueueIndex_ = (qCount >= 2u) ? 1u : 0u;
            usingLowGlobalPriority_ = (enableGlobalLowPrio && globalPrioExtName != nullptr);
        }
        return r;
    };

    res = VK_ERROR_INITIALIZATION_FAILED;
    if (availQueues >= 2u && globalPrioExtName != nullptr) {
        res = tryCreate(2u, true);
    }
    if (device_ == VK_NULL_HANDLE && availQueues >= 2u) {
        res = tryCreate(2u, false);
    }
    if (device_ == VK_NULL_HANDLE && globalPrioExtName != nullptr) {
        res = tryCreate(1u, true);
    }
    if (device_ == VK_NULL_HANDLE) {
        res = tryCreate(1u, false);
    }

    if (res != VK_SUCCESS || device_ == VK_NULL_HANDLE) {
        initError_ = "vkCreateDevice rc=" + std::to_string(static_cast<int>(res));
        destroyUnlocked();
        return false;
    }

    vkGetDeviceQueue(device_, computeQueueFamily_, computeQueueIndex_, &computeQueue_);
    __android_log_print(
        ANDROID_LOG_INFO, kVkTag,
        "Vulkan Compute Queue ready: %s qf=%u idx=%u/%u lowGlobalPrio=%d ahb=%d",
        deviceName_.c_str(), computeQueueFamily_, computeQueueIndex_, computeQueueCount_,
        usingLowGlobalPriority_ ? 1 : 0, hasExternalAhb_ ? 1 : 0);
    if (hasExternalAhb_) {
        pfnGetAhbProps_ = reinterpret_cast<PFN_vkGetAndroidHardwareBufferPropertiesANDROID>(
            vkGetDeviceProcAddr(device_, "vkGetAndroidHardwareBufferPropertiesANDROID"));
    }

    VkCommandPoolCreateInfo cpci {};
    cpci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    cpci.queueFamilyIndex = computeQueueFamily_;
    if (vkCreateCommandPool(device_, &cpci, nullptr, &cmdPool_) != VK_SUCCESS) {
        initError_ = "vkCreateCommandPool failed";
        destroyUnlocked();
        return false;
    }

    VkCommandBufferAllocateInfo cbai {};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = cmdPool_;
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (vkAllocateCommandBuffers(device_, &cbai, &cmdBuf_) != VK_SUCCESS) {
        initError_ = "vkAllocateCommandBuffers failed";
        destroyUnlocked();
        return false;
    }

    VkFenceCreateInfo fci {};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (vkCreateFence(device_, &fci, nullptr, &fence_) != VK_SUCCESS) {
        initError_ = "vkCreateFence failed";
        destroyUnlocked();
        return false;
    }

    // Samplers
    VkSamplerCreateInfo sci {};
    sci.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
    sci.magFilter = VK_FILTER_LINEAR;
    sci.minFilter = VK_FILTER_LINEAR;
    sci.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
    sci.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sci.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sci.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sci.maxLod = 0.0f;
    if (vkCreateSampler(device_, &sci, nullptr, &linearSampler_) != VK_SUCCESS) {
        initError_ = "vkCreateSampler linear failed";
        destroyUnlocked();
        return false;
    }
    sci.magFilter = VK_FILTER_NEAREST;
    sci.minFilter = VK_FILTER_NEAREST;
    if (vkCreateSampler(device_, &sci, nullptr, &nearestSampler_) != VK_SUCCESS) {
        initError_ = "vkCreateSampler nearest failed";
        destroyUnlocked();
        return false;
    }

    // Helper to create compute pipeline from embedded SPIR-V
    auto buildPipe = [&](
        const std::vector<VkDescriptorSetLayoutBinding>& bindings,
        uint32_t pushConstSize,
        const uint32_t* spvWords,
        size_t spvBytes,
        VkDescriptorSetLayout& outDsl,
        VkPipelineLayout& outPl,
        VkPipeline& outPipe) -> bool {
        VkDescriptorSetLayoutCreateInfo dslci {};
        dslci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        dslci.bindingCount = static_cast<uint32_t>(bindings.size());
        dslci.pBindings = bindings.data();
        if (vkCreateDescriptorSetLayout(device_, &dslci, nullptr, &outDsl) != VK_SUCCESS) return false;

        VkPushConstantRange pcr {};
        pcr.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
        pcr.offset = 0;
        pcr.size = pushConstSize;

        VkPipelineLayoutCreateInfo plci {};
        plci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        plci.setLayoutCount = 1;
        plci.pSetLayouts = &outDsl;
        plci.pushConstantRangeCount = (pushConstSize > 0) ? 1U : 0U;
        plci.pPushConstantRanges = (pushConstSize > 0) ? &pcr : nullptr;
        if (vkCreatePipelineLayout(device_, &plci, nullptr, &outPl) != VK_SUCCESS) return false;

        VkShaderModuleCreateInfo smci {};
        smci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        smci.codeSize = spvBytes;
        smci.pCode = spvWords;
        VkShaderModule mod = VK_NULL_HANDLE;
        if (vkCreateShaderModule(device_, &smci, nullptr, &mod) != VK_SUCCESS) return false;

        VkComputePipelineCreateInfo cpci2 {};
        cpci2.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cpci2.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cpci2.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cpci2.stage.module = mod;
        cpci2.stage.pName = "main";
        cpci2.layout = outPl;

        VkResult pr = vkCreateComputePipelines(device_, VK_NULL_HANDLE, 1, &cpci2, nullptr, &outPipe);
        vkDestroyShaderModule(device_, mod, nullptr);
        return (pr == VK_SUCCESS && outPipe != VK_NULL_HANDLE);
    };

    auto bnd = [](uint32_t binding, VkDescriptorType type) {
        VkDescriptorSetLayoutBinding b {};
        b.binding = binding;
        b.descriptorType = type;
        b.descriptorCount = 1;
        b.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
        return b;
    };

    // Pipeline 1: 01_ref_demosaic.comp
    if (!buildPipe(
            {bnd(0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
             bnd(1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
             bnd(2, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)},
            sizeof(DemosaicPushConsts),
            kSpvRefDemosaic, sizeof(kSpvRefDemosaic),
            dslDemosaic_, plDemosaic_, pipeDemosaic_)) {
        initError_ = "Failed to compile 01_ref_demosaic pipeline";
        destroyUnlocked();
        return false;
    }

    // Pipeline 2: 02_sabre_bayer_accum.comp
    if (!buildPipe(
            {bnd(0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
             bnd(1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
             bnd(2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
             bnd(3, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
             bnd(4, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
             bnd(5, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)},
            0,
            kSpvSabreAccum, sizeof(kSpvSabreAccum),
            dslAccum_, plAccum_, pipeAccum_)) {
        initError_ = "Failed to compile 02_sabre_bayer_accum pipeline";
        destroyUnlocked();
        return false;
    }

    // Pipeline 3: 03_hdr_resolve_grade.comp (binding 5: user 3D LUT, binding 6: baked 33^3 Preset 3D LUT)
    if (!buildPipe(
            {bnd(0, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
             bnd(1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
             bnd(2, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
             bnd(3, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE),
             bnd(4, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER),
             bnd(5, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
             bnd(6, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)},
            0,
            kSpvHdrResolve, sizeof(kSpvHdrResolve),
            dslResolve_, plResolve_, pipeResolve_)) {
        initError_ = "Failed to compile 03_hdr_resolve_grade pipeline";
        destroyUnlocked();
        return false;
    }

    // Pipeline 4: 04_chroma_psf_finish.comp
    if (!buildPipe(
            {bnd(0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER),
             bnd(1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)},
            sizeof(FinishPushConsts),
            kSpvChromaFinish, sizeof(kSpvChromaFinish),
            dslFinish_, plFinish_, pipeFinish_)) {
        initError_ = "Failed to compile 04_chroma_psf_finish pipeline";
        destroyUnlocked();
        return false;
    }

    if (!syncCustomLut3DUnlocked() || !syncPresetLut3DUnlocked()) {
        initError_ = "Failed to initialize dual 3D LUT Vulkan textures";
        destroyUnlocked();
        return false;
    }

    __android_log_print(ANDROID_LOG_INFO, kVkTag,
                        "Vulkan 1.3 Compute Engine initialized on %s (qf=%u, extAHB=%d, foreign=%d, 3DLUT=%d/%d)",
                        deviceName_.c_str(), computeQueueFamily_,
                        hasExternalAhb_ ? 1 : 0, hasQueueFamilyForeign_ ? 1 : 0, lut3DGpuSize_, presetLut3DGpuSize_);
    return true;
}

void VulkanComputeEngine::destroyUnlocked() {
    if (device_ != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(device_);
        destroyImage(lut3DImg_);
        lut3DGpuSize_ = 0;
        lutDirty_ = true;
        destroyImage(presetLut3DImg_);
        presetLut3DGpuSize_ = 0;
        presetLutDirty_ = true;

        auto dp = [&](VkPipeline& p, VkPipelineLayout& pl, VkDescriptorSetLayout& dsl) {
            if (p != VK_NULL_HANDLE) { vkDestroyPipeline(device_, p, nullptr); p = VK_NULL_HANDLE; }
            if (pl != VK_NULL_HANDLE) { vkDestroyPipelineLayout(device_, pl, nullptr); pl = VK_NULL_HANDLE; }
            if (dsl != VK_NULL_HANDLE) { vkDestroyDescriptorSetLayout(device_, dsl, nullptr); dsl = VK_NULL_HANDLE; }
        };
        dp(pipeDemosaic_, plDemosaic_, dslDemosaic_);
        dp(pipeAccum_, plAccum_, dslAccum_);
        dp(pipeResolve_, plResolve_, dslResolve_);
        dp(pipeFinish_, plFinish_, dslFinish_);

        if (linearSampler_ != VK_NULL_HANDLE) { vkDestroySampler(device_, linearSampler_, nullptr); linearSampler_ = VK_NULL_HANDLE; }
        if (nearestSampler_ != VK_NULL_HANDLE) { vkDestroySampler(device_, nearestSampler_, nullptr); nearestSampler_ = VK_NULL_HANDLE; }
        if (fence_ != VK_NULL_HANDLE) { vkDestroyFence(device_, fence_, nullptr); fence_ = VK_NULL_HANDLE; }
        if (cmdPool_ != VK_NULL_HANDLE) { vkDestroyCommandPool(device_, cmdPool_, nullptr); cmdPool_ = VK_NULL_HANDLE; }
        vkDestroyDevice(device_, nullptr);
        device_ = VK_NULL_HANDLE;
    }
    if (vkInstance_ != VK_NULL_HANDLE) {
        vkDestroyInstance(vkInstance_, nullptr);
        vkInstance_ = VK_NULL_HANDLE;
    }
    ready_ = false;
}

int32_t VulkanComputeEngine::findMemoryType(
    uint32_t typeBits, VkMemoryPropertyFlags required, VkMemoryPropertyFlags preferred) const {
    if (preferred != 0) {
        for (uint32_t i = 0; i < memProps_.memoryTypeCount; ++i) {
            if ((typeBits & (1U << i)) &&
                (memProps_.memoryTypes[i].propertyFlags & (required | preferred)) == (required | preferred)) {
                return static_cast<int32_t>(i);
            }
        }
    }
    for (uint32_t i = 0; i < memProps_.memoryTypeCount; ++i) {
        if ((typeBits & (1U << i)) &&
            (memProps_.memoryTypes[i].propertyFlags & required) == required) {
            return static_cast<int32_t>(i);
        }
    }
    return -1;
}

bool VulkanComputeEngine::createImage2D(
    uint32_t width, uint32_t height, VkFormat format, VkImageUsageFlags usage, ImageAlloc& out) {
    VkImageCreateInfo ici {};
    ici.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    ici.imageType = VK_IMAGE_TYPE_2D;
    ici.format = format;
    ici.extent = {width, height, 1};
    ici.mipLevels = 1;
    ici.arrayLayers = 1;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = usage;
    ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    if (vkCreateImage(device_, &ici, nullptr, &out.image) != VK_SUCCESS) return false;

    VkMemoryRequirements mr {};
    vkGetImageMemoryRequirements(device_, out.image, &mr);
    int32_t memIdx = findMemoryType(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (memIdx < 0) memIdx = findMemoryType(mr.memoryTypeBits, 0);
    if (memIdx < 0) { destroyImage(out); return false; }

    VkMemoryAllocateInfo mai {};
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = mr.size;
    mai.memoryTypeIndex = static_cast<uint32_t>(memIdx);
    if (vkAllocateMemory(device_, &mai, nullptr, &out.memory) != VK_SUCCESS) {
        destroyImage(out);
        return false;
    }
    if (vkBindImageMemory(device_, out.image, out.memory, 0) != VK_SUCCESS) {
        destroyImage(out);
        return false;
    }

    VkImageViewCreateInfo ivci {};
    ivci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    ivci.image = out.image;
    ivci.viewType = VK_IMAGE_VIEW_TYPE_2D;
    ivci.format = format;
    ivci.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    if (vkCreateImageView(device_, &ivci, nullptr, &out.view) != VK_SUCCESS) {
        destroyImage(out);
        return false;
    }
    return true;
}

bool VulkanComputeEngine::createImage3D(
    uint32_t size, VkFormat format, VkImageUsageFlags usage, ImageAlloc& out) {
    VkImageCreateInfo ici {};
    ici.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    ici.imageType = VK_IMAGE_TYPE_3D;
    ici.format = format;
    ici.extent = {size, size, size};
    ici.mipLevels = 1;
    ici.arrayLayers = 1;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = usage;
    ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    if (vkCreateImage(device_, &ici, nullptr, &out.image) != VK_SUCCESS) return false;

    VkMemoryRequirements mr {};
    vkGetImageMemoryRequirements(device_, out.image, &mr);
    int32_t memIdx = findMemoryType(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (memIdx < 0) memIdx = findMemoryType(mr.memoryTypeBits, 0);
    if (memIdx < 0) { destroyImage(out); return false; }

    VkMemoryAllocateInfo mai {};
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = mr.size;
    mai.memoryTypeIndex = static_cast<uint32_t>(memIdx);
    if (vkAllocateMemory(device_, &mai, nullptr, &out.memory) != VK_SUCCESS) {
        destroyImage(out);
        return false;
    }
    if (vkBindImageMemory(device_, out.image, out.memory, 0) != VK_SUCCESS) {
        destroyImage(out);
        return false;
    }

    VkImageViewCreateInfo ivci {};
    ivci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    ivci.image = out.image;
    ivci.viewType = VK_IMAGE_VIEW_TYPE_3D;
    ivci.format = format;
    ivci.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    if (vkCreateImageView(device_, &ivci, nullptr, &out.view) != VK_SUCCESS) {
        destroyImage(out);
        return false;
    }
    return true;
}

bool VulkanComputeEngine::syncLutSlotUnlocked(
    ImageAlloc& gpuImg, int& gpuSize,
    int pendingSize, const std::vector<uint8_t>& pendingRgba,
    bool hasPending, bool& dirtyFlag) {
    if (!dirtyFlag && gpuImg.image != VK_NULL_HANDLE && gpuSize >= 2) {
        return true;
    }
    const bool useCustom = hasPending && pendingSize >= 2 &&
        pendingRgba.size() >= static_cast<size_t>(pendingSize) * pendingSize * pendingSize * 4ULL;
    const uint32_t n = useCustom ? static_cast<uint32_t>(pendingSize) : 2U;

    static constexpr uint8_t kIdentity2x2x2[32] = {
          0,   0,   0, 255,   255,   0,   0, 255,
          0, 255,   0, 255,   255, 255,   0, 255,
          0,   0, 255, 255,   255,   0, 255, 255,
          0, 255, 255, 255,   255, 255, 255, 255,
    };
    const uint8_t* srcData = useCustom ? pendingRgba.data() : kIdentity2x2x2;
    const VkDeviceSize byteSize = static_cast<VkDeviceSize>(n) * n * n * 4ULL;

    BufferAlloc stage;
    if (!createBuffer(byteSize, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, true, stage)) {
        return false;
    }
    std::memcpy(stage.mapped, srcData, static_cast<size_t>(byteSize));
    if (!stage.coherent) {
        VkMappedMemoryRange r {VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, stage.memory, 0, VK_WHOLE_SIZE};
        vkFlushMappedMemoryRanges(device_, 1, &r);
    }

    ImageAlloc nextImg;
    bool ok = createImage3D(n, VK_FORMAT_R8G8B8A8_UNORM,
                            VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, nextImg);
    if (ok && beginCmd()) {
        cmdTransitionImage(nextImg.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                           0, VK_ACCESS_TRANSFER_WRITE_BIT,
                           VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
        VkBufferImageCopy region {};
        region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        region.imageExtent = {n, n, n};
        vkCmdCopyBufferToImage(cmdBuf_, stage.buffer, nextImg.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
        cmdTransitionImage(nextImg.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                           VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                           VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        ok = submitAndWait();
    } else {
        ok = false;
    }
    destroyBuffer(stage);

    if (!ok) {
        destroyImage(nextImg);
        return false;
    }

    destroyImage(gpuImg);
    gpuImg = nextImg;
    gpuSize = static_cast<int>(n);
    dirtyFlag = false;
    return true;
}

bool VulkanComputeEngine::syncCustomLut3DUnlocked() {
    return syncLutSlotUnlocked(lut3DImg_, lut3DGpuSize_, pendingLutSize_, pendingLutRgba_, hasCustomLut_, lutDirty_);
}

bool VulkanComputeEngine::syncPresetLut3DUnlocked() {
    return syncLutSlotUnlocked(
        presetLut3DImg_, presetLut3DGpuSize_, pendingPresetLutSize_,
        pendingPresetLutRgba_, hasPresetLut_, presetLutDirty_);
}

void VulkanComputeEngine::destroyImage(ImageAlloc& img) {
    if (img.view != VK_NULL_HANDLE) { vkDestroyImageView(device_, img.view, nullptr); img.view = VK_NULL_HANDLE; }
    if (img.image != VK_NULL_HANDLE) { vkDestroyImage(device_, img.image, nullptr); img.image = VK_NULL_HANDLE; }
    if (img.memory != VK_NULL_HANDLE) { vkFreeMemory(device_, img.memory, nullptr); img.memory = VK_NULL_HANDLE; }
    img.isExternalAhb = false;
}

bool VulkanComputeEngine::createBuffer(
    VkDeviceSize size, VkBufferUsageFlags usage, VkMemoryPropertyFlags props,
    bool mapPersistent, BufferAlloc& out) {
    VkBufferCreateInfo bci {};
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.size = size;
    bci.usage = usage;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (vkCreateBuffer(device_, &bci, nullptr, &out.buffer) != VK_SUCCESS) return false;

    VkMemoryRequirements mr {};
    vkGetBufferMemoryRequirements(device_, out.buffer, &mr);
    int32_t memIdx = findMemoryType(
        mr.memoryTypeBits, props,
        VK_MEMORY_PROPERTY_HOST_CACHED_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (memIdx < 0) memIdx = findMemoryType(mr.memoryTypeBits, props);
    if (memIdx < 0) { destroyBuffer(out); return false; }

    VkMemoryAllocateInfo mai {};
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = mr.size;
    mai.memoryTypeIndex = static_cast<uint32_t>(memIdx);
    if (vkAllocateMemory(device_, &mai, nullptr, &out.memory) != VK_SUCCESS) {
        destroyBuffer(out);
        return false;
    }
    if (vkBindBufferMemory(device_, out.buffer, out.memory, 0) != VK_SUCCESS) {
        destroyBuffer(out);
        return false;
    }
    out.size = size;
    out.coherent = (memProps_.memoryTypes[memIdx].propertyFlags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0;
    if (mapPersistent) {
        if (vkMapMemory(device_, out.memory, 0, size, 0, &out.mapped) != VK_SUCCESS) {
            destroyBuffer(out);
            return false;
        }
    }
    return true;
}

void VulkanComputeEngine::destroyBuffer(BufferAlloc& buf) {
    if (buf.mapped != nullptr && buf.memory != VK_NULL_HANDLE) {
        vkUnmapMemory(device_, buf.memory);
        buf.mapped = nullptr;
    }
    if (buf.buffer != VK_NULL_HANDLE) { vkDestroyBuffer(device_, buf.buffer, nullptr); buf.buffer = VK_NULL_HANDLE; }
    if (buf.memory != VK_NULL_HANDLE) { vkFreeMemory(device_, buf.memory, nullptr); buf.memory = VK_NULL_HANDLE; }
    buf.size = 0;
}

bool VulkanComputeEngine::beginCmd() {
    vkResetCommandBuffer(cmdBuf_, 0);
    VkCommandBufferBeginInfo bi {};
    bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    return vkBeginCommandBuffer(cmdBuf_, &bi) == VK_SUCCESS;
}

bool VulkanComputeEngine::submitAndWait() {
    if (vkEndCommandBuffer(cmdBuf_) != VK_SUCCESS) return false;
    vkResetFences(device_, 1, &fence_);
    VkSubmitInfo si {};
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmdBuf_;
    if (vkQueueSubmit(computeQueue_, 1, &si, fence_) != VK_SUCCESS) return false;
    return vkWaitForFences(device_, 1, &fence_, VK_TRUE, 15ULL * 1000ULL * 1000ULL * 1000ULL) == VK_SUCCESS;
}

void VulkanComputeEngine::cmdTransitionImage(
    VkImage img,
    VkImageLayout oldLayout,
    VkImageLayout newLayout,
    VkAccessFlags srcAccess,
    VkAccessFlags dstAccess,
    VkPipelineStageFlags srcStage,
    VkPipelineStageFlags dstStage,
    uint32_t srcQueueFamily,
    uint32_t dstQueueFamily) {
    VkImageMemoryBarrier bar {};
    bar.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    bar.srcAccessMask = srcAccess;
    bar.dstAccessMask = dstAccess;
    bar.oldLayout = oldLayout;
    bar.newLayout = newLayout;
    bar.srcQueueFamilyIndex = srcQueueFamily;
    bar.dstQueueFamilyIndex = dstQueueFamily;
    bar.image = img;
    bar.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmdBuf_, srcStage, dstStage, 0, 0, nullptr, 0, nullptr, 1, &bar);
}

bool VulkanComputeEngine::importAhbOrStageRaw16(
    const VkRawFrameInput& frame,
    int width,
    int height,
    ImageAlloc& outImg,
    bool& usedZeroCopyAhb) {
    usedZeroCopyAhb = false;

    // Path 1: Zero-Copy VK_ANDROID_external_memory_android_hardware_buffer -> VK_FORMAT_R16_UINT VkImage!
    // Verified on POCO X7 Pro (rodin) Mali-G720 MC7: vkFmt=74 (VK_FORMAT_R16_UINT), memBits=0x2!
    if (frame.ahb != nullptr && hasExternalAhb_ && pfnGetAhbProps_ != nullptr) {
        VkAndroidHardwareBufferFormatPropertiesANDROID fmtProps {};
        fmtProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID;

        VkAndroidHardwareBufferPropertiesANDROID ahbProps {};
        ahbProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
        ahbProps.pNext = &fmtProps;

        if (pfnGetAhbProps_(device_, frame.ahb, &ahbProps) == VK_SUCCESS &&
            ahbProps.allocationSize > 0 &&
            fmtProps.format == VK_FORMAT_R16_UINT) {
            AHardwareBuffer_Desc ahbDesc {};
            AHardwareBuffer_describe(frame.ahb, &ahbDesc);
            const uint32_t imgW = (ahbDesc.width > 0) ? ahbDesc.width : static_cast<uint32_t>(width);
            const uint32_t imgH = (ahbDesc.height > 0) ? ahbDesc.height : static_cast<uint32_t>(height);

            VkExternalMemoryImageCreateInfo extIci {};
            extIci.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
            extIci.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;

            VkImageCreateInfo ici {};
            ici.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
            ici.pNext = &extIci;
            ici.imageType = VK_IMAGE_TYPE_2D;
            ici.format = VK_FORMAT_R16_UINT;
            ici.extent = {imgW, imgH, 1};
            ici.mipLevels = 1;
            ici.arrayLayers = 1;
            ici.samples = VK_SAMPLE_COUNT_1_BIT;
            ici.tiling = VK_IMAGE_TILING_OPTIMAL;
            ici.usage = VK_IMAGE_USAGE_SAMPLED_BIT;
            ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
            ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

            int32_t memIdx = findMemoryType(ahbProps.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            if (memIdx < 0) memIdx = findMemoryType(ahbProps.memoryTypeBits, 0);

            if (memIdx >= 0 && vkCreateImage(device_, &ici, nullptr, &outImg.image) == VK_SUCCESS) {
                VkMemoryDedicatedAllocateInfo dedAi {};
                dedAi.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
                dedAi.image = outImg.image;

                VkImportAndroidHardwareBufferInfoANDROID impInfo {};
                impInfo.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
                impInfo.pNext = &dedAi;
                impInfo.buffer = frame.ahb;

                VkMemoryAllocateInfo mai {};
                mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
                mai.pNext = &impInfo;
                mai.allocationSize = ahbProps.allocationSize;
                mai.memoryTypeIndex = static_cast<uint32_t>(memIdx);

                if (vkAllocateMemory(device_, &mai, nullptr, &outImg.memory) == VK_SUCCESS &&
                    vkBindImageMemory(device_, outImg.image, outImg.memory, 0) == VK_SUCCESS) {
                    VkImageViewCreateInfo ivci {};
                    ivci.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
                    ivci.image = outImg.image;
                    ivci.viewType = VK_IMAGE_VIEW_TYPE_2D;
                    ivci.format = VK_FORMAT_R16_UINT;
                    ivci.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
                    if (vkCreateImageView(device_, &ivci, nullptr, &outImg.view) == VK_SUCCESS) {
                        outImg.isExternalAhb = true;
                        usedZeroCopyAhb = true;
                        return true;
                    }
                }
                destroyImage(outImg);
            }
        }
    }

    // Path 2: Safe Staged Fallback into VK_FORMAT_R16_UINT VkImage (if AHB import rejected on a non-rodin GPU)
    const uint16_t* srcPtr = frame.cpuFallbackPtr;
    void* tempAhbPtr = nullptr;
    int stridePx = (frame.rowStridePixels >= width) ? frame.rowStridePixels : width;
    if (!srcPtr && frame.ahb != nullptr) {
        AHardwareBuffer_Desc desc {};
        AHardwareBuffer_describe(frame.ahb, &desc);
        if (AHardwareBuffer_lock(frame.ahb, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, &tempAhbPtr) == 0 && tempAhbPtr) {
            srcPtr = static_cast<const uint16_t*>(tempAhbPtr);
            if (static_cast<int>(desc.stride) >= width) stridePx = static_cast<int>(desc.stride);
        }
    }
    if (!srcPtr) return false;

    const VkDeviceSize byteSize = static_cast<VkDeviceSize>(width) * static_cast<VkDeviceSize>(height) * 2ULL;
    BufferAlloc stage;
    bool ok = createBuffer(byteSize, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, true, stage);
    if (ok) {
        uint16_t* dst = static_cast<uint16_t*>(stage.mapped);
        if (stridePx == width) {
            std::memcpy(dst, srcPtr, byteSize);
        } else {
            for (int y = 0; y < height; ++y) {
                std::memcpy(dst + static_cast<size_t>(y) * width,
                            srcPtr + static_cast<size_t>(y) * stridePx,
                            static_cast<size_t>(width) * 2ULL);
            }
        }
        if (!stage.coherent) {
            VkMappedMemoryRange r {VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, stage.memory, 0, VK_WHOLE_SIZE};
            vkFlushMappedMemoryRanges(device_, 1, &r);
        }
        ok = createImage2D(width, height, VK_FORMAT_R16_UINT,
                           VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, outImg);
        if (ok && beginCmd()) {
            cmdTransitionImage(outImg.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                               0, VK_ACCESS_TRANSFER_WRITE_BIT,
                               VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
            VkBufferImageCopy region {};
            region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            region.imageExtent = {static_cast<uint32_t>(width), static_cast<uint32_t>(height), 1};
            vkCmdCopyBufferToImage(cmdBuf_, stage.buffer, outImg.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
            cmdTransitionImage(outImg.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                               VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                               VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            ok = submitAndWait();
        } else {
            ok = false;
        }
    }
    destroyBuffer(stage);
    if (tempAhbPtr && frame.ahb) {
        AHardwareBuffer_unlock(frame.ahb, nullptr);
    }
    if (!ok) destroyImage(outImg);
    return ok;
}

static uint16_t floatToHalfBits(float f) {
    uint32_t x = 0;
    std::memcpy(&x, &f, sizeof(x));
    uint32_t sign = (x >> 16) & 0x8000U;
    int32_t exp = static_cast<int32_t>((x >> 23) & 0xFFU) - 127 + 15;
    uint32_t mant = x & 0x007FFFFFU;
    if (exp <= 0) {
        if (exp < -10) return static_cast<uint16_t>(sign);
        mant = (mant | 0x00800000U) >> (1 - exp);
        return static_cast<uint16_t>(sign | ((mant + 0x00001000U) >> 13));
    }
    if (exp >= 31) {
        return static_cast<uint16_t>(sign | 0x7BFFU);
    }
    uint32_t rounded = mant + 0x00001000U;
    if (rounded >= 0x00800000U) {
        rounded = 0;
        ++exp;
        if (exp >= 31) return static_cast<uint16_t>(sign | 0x7BFFU);
    }
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | (rounded >> 13));
}

bool VulkanComputeEngine::uploadLscImage(int cols, int rows, const float* rgba, ImageAlloc& outImg) {
    int w = std::max(1, cols);
    int h = std::max(1, rows);
    static constexpr float kIdentity[4] = {1.0f, 1.0f, 1.0f, 1.0f};
    const float* data = (rgba != nullptr && cols > 0 && rows > 0) ? rgba : kIdentity;
    if (!rgba || cols <= 0 || rows <= 0) { w = 1; h = 1; }

    // Use VK_FORMAT_R16G16B16A16_SFLOAT: mandated VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT
    // across Mali-G720 and all Vulkan 1.1-1.3 GPUs (whereas RGBA32F does NOT guarantee linear filtering!).
    const size_t elemCount = static_cast<size_t>(w) * static_cast<size_t>(h) * 4ULL;
    const VkDeviceSize byteSize = static_cast<VkDeviceSize>(elemCount) * sizeof(uint16_t);
    BufferAlloc stage;
    if (!createBuffer(byteSize, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, true, stage)) {
        return false;
    }
    auto* dstHalf = static_cast<uint16_t*>(stage.mapped);
    for (size_t i = 0; i < elemCount; ++i) {
        dstHalf[i] = floatToHalfBits(data[i]);
    }
    if (!stage.coherent) {
        VkMappedMemoryRange r {VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, stage.memory, 0, VK_WHOLE_SIZE};
        vkFlushMappedMemoryRanges(device_, 1, &r);
    }

    bool ok = createImage2D(w, h, VK_FORMAT_R16G16B16A16_SFLOAT,
                            VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, outImg);
    if (ok && beginCmd()) {
        cmdTransitionImage(outImg.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                           0, VK_ACCESS_TRANSFER_WRITE_BIT,
                           VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
        VkBufferImageCopy region {};
        region.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        region.imageExtent = {static_cast<uint32_t>(w), static_cast<uint32_t>(h), 1};
        vkCmdCopyBufferToImage(cmdBuf_, stage.buffer, outImg.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
        cmdTransitionImage(outImg.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                           VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                           VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
        ok = submitAndWait();
    } else {
        ok = false;
    }
    destroyBuffer(stage);
    if (!ok) destroyImage(outImg);
    return ok;
}

VkDevelopOutput VulkanComputeEngine::developSabreBurstToJpegFd(const VkDevelopRequest& req) {
    setpriority(PRIO_PROCESS, 0, 10);
    VkDevelopOutput out;
    std::lock_guard<std::mutex> lock(mtx_);

    if (!initAttempted_) {
        initAttempted_ = true;
        ready_ = initUnlocked();
    }
    if (!ready_) {
        out.errorMsg = "Vulkan Compute unavailable: " + initError_;
        return out;
    }
    if (req.frames.empty() || req.rawWidth <= 0 || req.rawHeight <= 0 || req.outFd < 0) {
        out.errorMsg = "Invalid Vulkan develop parameters";
        return out;
    }

    auto tVkStart = std::chrono::steady_clock::now();

    // Compute upright dimensions matching CinemaGlEngine exact geometry
    const bool rot90 = (req.sensorRotation == 90 || req.sensorRotation == 270);
    const int baseW = rot90 ? req.rawHeight : req.rawWidth;
    const int baseH = rot90 ? req.rawWidth : req.rawHeight;
    const float scale = std::clamp(req.upscaleFactor, 1.0f, 2.0f);
    const float z = std::max(1.0f, req.zoomRatio);
    // Optical-feel 1.2x-2.0x Cropped-ROI Bayer Sabre SR:
    // At 1x (z <= 1.05), effectiveOutScale == scale (100% identical to v14.0.1 6144x8192!).
    // At 2x (z == 2.0), avoid over-stretching the cropped 6MP sensor ROI to 50MP (4x linear stretch = soft);
    // instead output a crisp ~24MP Sabre frame (~1.41x linear over ROI -> true optical detail!) and pass
    // effectiveSubpixelScale = effectiveOutScale * z into Bayer splat & optical PSF shaders!
    const float effectiveOutScale = (scale > 1.25f && z > 1.15f)
        ? std::clamp(scale / std::sqrt(z), 1.0f, 2.0f)
        : scale;
    const float effectiveSubpixelScale = std::clamp(effectiveOutScale * z, 1.0f, 4.0f);
    const int outW = std::max(64, static_cast<int>(std::lround(baseW * effectiveOutScale)) & ~1);
    const int outH = std::max(64, static_cast<int>(std::lround(baseH * effectiveOutScale)) & ~1);

    const float srcAspect = static_cast<float>(baseW) / std::max(1.0f, static_cast<float>(baseH));
    const float dstAspect = static_cast<float>(outW) / std::max(1.0f, static_cast<float>(outH));
    const float baseCropX = (dstAspect > srcAspect) ? 1.0f : (dstAspect / srcAspect);
    const float baseCropY = (dstAspect > srcAspect) ? (srcAspect / dstAspect) : 1.0f;
    const float cropScaleX = baseCropX / z;
    const float cropScaleY = baseCropY / z;

    const int nFrames = static_cast<int>(req.frames.size());
    const int stripFboH = std::min(outH, kBaseStripH + kStripHalo * 2);

    // 1. Import all burst frames zero-copy as VK_FORMAT_R16_UINT VkImages
    std::vector<ImageAlloc> rawImages(nFrames);
    int zeroCopyCount = 0;
    for (int i = 0; i < nFrames; ++i) {
        bool zc = false;
        if (!importAhbOrStageRaw16(req.frames[i], req.rawWidth, req.rawHeight, rawImages[i], zc)) {
            for (auto& im : rawImages) destroyImage(im);
            out.errorMsg = "Failed to import RAW16 frame #" + std::to_string(i);
            return out;
        }
        if (zc) ++zeroCopyCount;
    }

    // 2. Upload LSC map + allocate RefLinear + 3 strip RGBA16F images + output strip buffer + UBOs
    ImageAlloc lscImg, refLinearImg, accRgbImg, accWImg, gradedImg;
    BufferAlloc accumUboBuf, resolveUboBuf, outStripBuf;
    VkDescriptorPool descPool = VK_NULL_HANDLE;

    auto cleanupAll = [&]() {
        if (descPool != VK_NULL_HANDLE) vkDestroyDescriptorPool(device_, descPool, nullptr);
        destroyBuffer(outStripBuf);
        destroyBuffer(resolveUboBuf);
        destroyBuffer(accumUboBuf);
        destroyImage(gradedImg);
        destroyImage(accWImg);
        destroyImage(accRgbImg);
        destroyImage(refLinearImg);
        destroyImage(lscImg);
        for (auto& im : rawImages) destroyImage(im);
    };

    if (!uploadLscImage(req.lscCols, req.lscRows, req.lscRgba, lscImg) ||
        !createImage2D(req.rawWidth, req.rawHeight, VK_FORMAT_R16G16B16A16_SFLOAT,
                       VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, refLinearImg) ||
        !createImage2D(outW, stripFboH, VK_FORMAT_R16G16B16A16_SFLOAT,
                       VK_IMAGE_USAGE_STORAGE_BIT, accRgbImg) ||
        !createImage2D(outW, stripFboH, VK_FORMAT_R16G16B16A16_SFLOAT,
                       VK_IMAGE_USAGE_STORAGE_BIT, accWImg) ||
        !createImage2D(outW, stripFboH, VK_FORMAT_R16G16B16A16_SFLOAT,
                       VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, gradedImg)) {
        cleanupAll();
        out.errorMsg = "Failed to allocate Vulkan compute strip images";
        return out;
    }

    // Align each AccumUbo slot to device minUniformBufferOffsetAlignment
    VkPhysicalDeviceProperties devProps {};
    vkGetPhysicalDeviceProperties(physDevice_, &devProps);
    const VkDeviceSize uboAlign = std::max<VkDeviceSize>(256, devProps.limits.minUniformBufferOffsetAlignment);
    const VkDeviceSize accumSlotStride = ((sizeof(AccumUboData) + uboAlign - 1) / uboAlign) * uboAlign;
    const VkDeviceSize outStripBytes = static_cast<VkDeviceSize>(outW) * static_cast<VkDeviceSize>(kBaseStripH) * 4ULL;

    if (!createBuffer(accumSlotStride * nFrames, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, true, accumUboBuf) ||
        !createBuffer(sizeof(ResolveUboData), VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
                      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, true, resolveUboBuf) ||
        !createBuffer(outStripBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT, true, outStripBuf)) {
        cleanupAll();
        out.errorMsg = "Failed to allocate Vulkan compute UBO/output buffers";
        return out;
    }

    if (!syncCustomLut3DUnlocked() || !syncPresetLut3DUnlocked()) {
        cleanupAll();
        out.errorMsg = "Failed to sync Vulkan dual 3D LUT images";
        return out;
    }

    // 3. Allocate Descriptor Pool & Descriptor Sets (1 demosaic + N accum + 1 resolve + 1 finish)
    VkDescriptorPoolSize poolSizes[] = {
        {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, static_cast<uint32_t>(6 + nFrames * 3)},
        {VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, static_cast<uint32_t>(4 + nFrames * 2)},
        {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, static_cast<uint32_t>(1 + nFrames)},
        {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1},
    };
    VkDescriptorPoolCreateInfo dpci {};
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.maxSets = static_cast<uint32_t>(3 + nFrames);
    dpci.poolSizeCount = 4;
    dpci.pPoolSizes = poolSizes;
    if (vkCreateDescriptorPool(device_, &dpci, nullptr, &descPool) != VK_SUCCESS) {
        cleanupAll();
        out.errorMsg = "vkCreateDescriptorPool failed";
        return out;
    }

    auto allocDs = [&](VkDescriptorSetLayout dsl) -> VkDescriptorSet {
        VkDescriptorSetAllocateInfo ai {};
        ai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        ai.descriptorPool = descPool;
        ai.descriptorSetCount = 1;
        ai.pSetLayouts = &dsl;
        VkDescriptorSet ds = VK_NULL_HANDLE;
        vkAllocateDescriptorSets(device_, &ai, &ds);
        return ds;
    };

    VkDescriptorSet dsDemosaic = allocDs(dslDemosaic_);
    std::vector<VkDescriptorSet> dsAccum(nFrames);
    for (int i = 0; i < nFrames; ++i) dsAccum[i] = allocDs(dslAccum_);
    VkDescriptorSet dsResolve = allocDs(dslResolve_);
    VkDescriptorSet dsFinish = allocDs(dslFinish_);

    // Write Descriptor Sets
    auto imgInfo = [](VkSampler s, VkImageView v, VkImageLayout l) {
        VkDescriptorImageInfo ii {};
        ii.sampler = s;
        ii.imageView = v;
        ii.imageLayout = l;
        return ii;
    };

    // DS Demosaic
    {
        VkDescriptorImageInfo iRaw = imgInfo(nearestSampler_, rawImages[0].view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        VkDescriptorImageInfo iLsc = imgInfo(linearSampler_, lscImg.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        VkDescriptorImageInfo iRef = imgInfo(VK_NULL_HANDLE, refLinearImg.view, VK_IMAGE_LAYOUT_GENERAL);
        VkWriteDescriptorSet w[3] {};
        w[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsDemosaic, 0, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &iRaw, nullptr, nullptr};
        w[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsDemosaic, 1, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &iLsc, nullptr, nullptr};
        w[2] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsDemosaic, 2, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &iRef, nullptr, nullptr};
        vkUpdateDescriptorSets(device_, 3, w, 0, nullptr);
    }

    // DS Accum (one per frame)
    for (int i = 0; i < nFrames; ++i) {
        VkDescriptorImageInfo iRaw = imgInfo(nearestSampler_, rawImages[i].view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        VkDescriptorImageInfo iLsc = imgInfo(linearSampler_, lscImg.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        VkDescriptorImageInfo iRef = imgInfo(linearSampler_, refLinearImg.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        VkDescriptorImageInfo iAccRgb = imgInfo(VK_NULL_HANDLE, accRgbImg.view, VK_IMAGE_LAYOUT_GENERAL);
        VkDescriptorImageInfo iAccW   = imgInfo(VK_NULL_HANDLE, accWImg.view, VK_IMAGE_LAYOUT_GENERAL);
        VkDescriptorBufferInfo bUbo {accumUboBuf.buffer, accumSlotStride * i, sizeof(AccumUboData)};
        VkWriteDescriptorSet w[6] {};
        w[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsAccum[i], 0, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &iRaw, nullptr, nullptr};
        w[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsAccum[i], 1, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &iLsc, nullptr, nullptr};
        w[2] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsAccum[i], 2, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &iRef, nullptr, nullptr};
        w[3] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsAccum[i], 3, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &iAccRgb, nullptr, nullptr};
        w[4] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsAccum[i], 4, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &iAccW, nullptr, nullptr};
        w[5] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsAccum[i], 5, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &bUbo, nullptr};
        vkUpdateDescriptorSets(device_, 6, w, 0, nullptr);
    }

    // DS Resolve (binding 5 = user custom 3D LUT, binding 6 = baked 33^3 Preset 3D LUT)
    {
        VkDescriptorImageInfo iAccRgb    = imgInfo(VK_NULL_HANDLE, accRgbImg.view, VK_IMAGE_LAYOUT_GENERAL);
        VkDescriptorImageInfo iAccW      = imgInfo(VK_NULL_HANDLE, accWImg.view, VK_IMAGE_LAYOUT_GENERAL);
        VkDescriptorImageInfo iRef       = imgInfo(linearSampler_, refLinearImg.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        VkDescriptorImageInfo iGraded    = imgInfo(VK_NULL_HANDLE, gradedImg.view, VK_IMAGE_LAYOUT_GENERAL);
        VkDescriptorImageInfo iLut3D     = imgInfo(linearSampler_, lut3DImg_.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        VkDescriptorImageInfo iPresetLut = imgInfo(linearSampler_, presetLut3DImg_.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        VkDescriptorBufferInfo bUbo {resolveUboBuf.buffer, 0, sizeof(ResolveUboData)};
        VkWriteDescriptorSet w[7] {};
        w[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsResolve, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &iAccRgb, nullptr, nullptr};
        w[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsResolve, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &iAccW, nullptr, nullptr};
        w[2] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsResolve, 2, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &iRef, nullptr, nullptr};
        w[3] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsResolve, 3, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, &iGraded, nullptr, nullptr};
        w[4] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsResolve, 4, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &bUbo, nullptr};
        w[5] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsResolve, 5, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &iLut3D, nullptr, nullptr};
        w[6] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsResolve, 6, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &iPresetLut, nullptr, nullptr};
        vkUpdateDescriptorSets(device_, 7, w, 0, nullptr);
    }

    // DS Finish
    {
        VkDescriptorImageInfo iGraded = imgInfo(linearSampler_, gradedImg.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        VkDescriptorBufferInfo bOut {outStripBuf.buffer, 0, outStripBytes};
        VkWriteDescriptorSet w[2] {};
        w[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFinish, 0, 0, 1, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, &iGraded, nullptr, nullptr};
        w[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFinish, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &bOut, nullptr};
        vkUpdateDescriptorSets(device_, 2, w, 0, nullptr);
    }

    // 4. STAGE 1 (ONCE): Acquire external AHB RAW16 images + pre-demosaic Frame #0 -> refLinearImg
    if (!beginCmd()) {
        cleanupAll();
        out.errorMsg = "beginCmd failed (Stage 1)";
        return out;
    }

    const uint32_t extSrcQueue = hasQueueFamilyForeign_ ? VK_QUEUE_FAMILY_FOREIGN_EXT : VK_QUEUE_FAMILY_EXTERNAL;
    for (int i = 0; i < nFrames; ++i) {
        if (rawImages[i].isExternalAhb) {
            // Preserve camera ISP data: transition from external GENERAL -> SHADER_READ_ONLY_OPTIMAL
            cmdTransitionImage(
                rawImages[i].image,
                VK_IMAGE_LAYOUT_GENERAL,
                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                0,
                VK_ACCESS_SHADER_READ_BIT,
                VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                extSrcQueue,
                computeQueueFamily_);
        }
    }
    cmdTransitionImage(refLinearImg.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL,
                       0, VK_ACCESS_SHADER_WRITE_BIT,
                       VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
    cmdTransitionImage(accRgbImg.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL,
                       0, VK_ACCESS_SHADER_WRITE_BIT,
                       VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
    cmdTransitionImage(accWImg.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL,
                       0, VK_ACCESS_SHADER_WRITE_BIT,
                       VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

    DemosaicPushConsts dpc {};
    dpc.rawSize[0] = req.rawWidth;
    dpc.rawSize[1] = req.rawHeight;
    dpc.lscSize[0] = std::max(1, req.lscCols);
    dpc.lscSize[1] = std::max(1, req.lscRows);
    std::memcpy(dpc.blackLevel4, req.blackLevel4, sizeof(dpc.blackLevel4));
    dpc.awbAndWhite[0] = req.awbGains[0];
    dpc.awbAndWhite[1] = req.awbGains[1];
    dpc.awbAndWhite[2] = req.awbGains[2];
    dpc.awbAndWhite[3] = req.whiteLevel;
    dpc.cfaPattern = req.cfaPattern;

    vkCmdBindPipeline(cmdBuf_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeDemosaic_);
    vkCmdBindDescriptorSets(cmdBuf_, VK_PIPELINE_BIND_POINT_COMPUTE, plDemosaic_, 0, 1, &dsDemosaic, 0, nullptr);
    vkCmdPushConstants(cmdBuf_, plDemosaic_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(dpc), &dpc);
    vkCmdDispatch(cmdBuf_, divUp(req.rawWidth, 16), divUp(req.rawHeight, 16), 1);

    cmdTransitionImage(refLinearImg.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                       VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
                       VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

    if (!submitAndWait()) {
        cleanupAll();
        out.errorMsg = "Stage 1 Reference Demosaic submit failed";
        return out;
    }

    // Compute XydriCamX V3.0 Sony LYT-600 Green-only Wiener & post-merge parameters (Photo + Night + Pure Zero)
    // Natural Photo baseline remains 100% IDENTICAL to verified v14.0.1!
    const float rawSigmaMid = static_cast<float>(estimateXydriNoiseSigma(req.iso, 0.14));
    const float effIso = static_cast<float>(req.iso) / std::sqrt(static_cast<float>(std::max(1, nFrames)));
    const float isoNorm = std::clamp((effIso - 100.0f) / 1300.0f, 0.0f, 1.0f);
    const float isoRawNorm = std::clamp((static_cast<float>(req.iso) - 180.0f) / 1300.0f, 0.0f, 1.0f);
    const bool isLogPreset = (req.grade.presetId >= 12 && req.grade.presetId <= 14);
    const bool isPureZero = req.isPureZero;

    // Per-sensor noise profile: keep ID=0 IMX882 (4096x3072) 100% IDENTICAL to verified v14.0.1!
    // Apply dedicated higher noise sigma & chroma denoise for smaller f/2.2 sensors (ID=2 UW 3264x2448, ID=1 Front 2592x1944).
    const bool isSmallSensor = (req.rawWidth <= 3400);
    const float sensorNoiseMul = isSmallSensor ? 1.45f : 1.0f;
    const float sensorFloorMul = isSmallSensor ? 1.35f : 1.0f;
    const float sensorChromaBoost = isSmallSensor ? 0.12f : 0.0f;

    const float baseNoiseSigma = (req.isNightMode
        ? std::max(rawSigmaMid * 2.55f, 0.016f)
        : std::max(rawSigmaMid * 2.15f, 0.012f)) * sensorNoiseMul;
    const float shotNoiseScale = (req.isNightMode
        ? std::clamp(0.022f + std::sqrt(std::max(100, req.iso) / 400.0f) * 0.020f, 0.022f, 0.105f)
        : std::clamp(0.018f + std::sqrt(std::max(100, req.iso) / 400.0f) * 0.018f, 0.018f, 0.085f)) * sensorNoiseMul;

    const float chromaStrength = isPureZero
        ? 0.35f
        : (req.isNightMode
            ? std::clamp(std::max(0.86f, req.grade.denoise) + isoRawNorm * 0.12f + sensorChromaBoost, 0.86f, 0.98f)
            : std::clamp(std::max(0.76f, req.grade.denoise) + isoRawNorm * 0.18f + sensorChromaBoost, 0.76f, 0.98f));
    const float lumaDenoise = isPureZero
        ? 0.0f
        : (req.isNightMode
            ? std::clamp(0.24f + isoNorm * 0.56f + std::max(0.0f, req.grade.denoise - 0.15f) * 0.25f, 0.20f, 0.78f)
            : std::clamp(0.08f + isoNorm * 0.48f + std::max(0.0f, req.grade.denoise - 0.15f) * 0.25f, 0.06f, 0.62f));
    const float noiseFloor = (req.isNightMode
        ? std::clamp(0.0055f + isoNorm * 0.018f + isoRawNorm * 0.0040f, 0.0055f, 0.028f)
        : std::clamp(0.0038f + isoNorm * 0.014f + isoRawNorm * 0.0028f, 0.0038f, 0.022f)) * sensorFloorMul;
    const float upscaleSharpBase = (effectiveSubpixelScale > 1.25f) ? 1.20f : 1.14f;
    const float optSharpScale = std::clamp(req.grade.opticalSharpnessScale, 0.60f, 1.15f);
    const float sabreSharp = isPureZero
        ? 0.0f
        : ((req.isNightMode
            ? std::clamp((0.98f - isoNorm * 0.22f) + req.grade.sharpness * 0.80f, 0.55f, 1.85f)
            : std::clamp((upscaleSharpBase - isoNorm * 0.24f) + req.grade.sharpness * 0.85f, 0.65f, 2.10f)) * optSharpScale);
    const float hdrPlusLtm = (!isPureZero && !isLogPreset)
        ? (req.isNightMode ? 0.95f : std::clamp(req.grade.hdrLtmStrength, 0.0f, 1.0f))
        : 0.0f;
    const bool applyCustomLutNow = req.grade.applyCustomLut && hasCustomLut_ &&
        lut3DGpuSize_ >= 2 && req.grade.lutIntensity > 0.005f;
    const bool applyPresetLutNow = req.grade.applyPresetLut && hasPresetLut_ &&
        presetLut3DGpuSize_ >= 2 && req.grade.presetIntensity > 0.005f && !isLogPreset;
    const bool emitUltraHdr = req.ultraHdrEnabled && !isLogPreset;

    // 5. Begin Zero-Heap Streaming Q98 4:4:4 JPEG Encoder (with inline APP1 Exif + optional ISO 21496-1 Ultra HDR!)
    StreamingJpegEncoder jpegEnc;
    const JpegExifInfo* exifPtr = req.hasExif ? &req.exif : nullptr;
    if (!jpegEnc.begin(req.outFd, outW, outH, req.jpegQuality, exifPtr, emitUltraHdr, 2.5f)) {
        cleanupAll();
        out.errorMsg = "StreamingJpegEncoder::begin failed";
        return out;
    }

    out.thumbRgba160.assign(static_cast<size_t>(kThumbSize) * kThumbSize * 4, 255);
    const int gmW = emitUltraHdr ? std::max(16, (outW + 3) / 4) : 0;
    const int gmH = emitUltraHdr ? std::max(16, (outH + 3) / 4) : 0;
    std::vector<uint8_t> gainmapBuf;
    if (emitUltraHdr) {
        gainmapBuf.assign(static_cast<size_t>(gmW) * static_cast<size_t>(gmH), 0);
    }
    const float outAspect = static_cast<float>(outW) / static_cast<float>(std::max(1, outH));
    double jpegAccumMs = 0.0;

    // 6. STAGE 2 (TILED STRIP LOOP): Staggered 4-frame Accum batches -> Resolve+Grade+Dual3DLUT (FP16) -> Chroma+LTM+PSF -> Stream JPEG!
    constexpr int kAccumBatchFrames = 4;
    const int numStrips = (outH + kBaseStripH - 1) / kBaseStripH;
    for (int sIdx = 0; sIdx < numStrips; ++sIdx) {
        const int yOutStart = sIdx * kBaseStripH;
        const int yOutH = std::min(kBaseStripH, outH - yOutStart);
        if (yOutH <= 0) break;

        const int padTop = std::min(kStripHalo, yOutStart);
        const int padBot = std::min(kStripHalo, outH - (yOutStart + yOutH));
        const int renderY0 = yOutStart - padTop;
        const int renderH = yOutH + padTop + padBot;

        // Populate all N AccumUbo slots for this strip
        for (int f = 0; f < nFrames; ++f) {
            auto* u = reinterpret_cast<AccumUboData*>(
                static_cast<uint8_t*>(accumUboBuf.mapped) + accumSlotStride * f);
            u->dims[0] = req.rawWidth;
            u->dims[1] = req.rawHeight;
            u->dims[2] = outW;
            u->dims[3] = outH;
            u->stripInfo[0] = renderY0;
            u->stripInfo[1] = renderH;
            u->stripInfo[2] = std::max(1, req.lscCols);
            u->stripInfo[3] = std::max(1, req.lscRows);
            u->flags[0] = req.cfaPattern;
            u->flags[1] = req.sensorRotation;
            u->flags[2] = req.mirrorX ? 1 : 0;
            u->flags[3] = (f == 0) ? 3 : (req.isLongExposure ? 4 : (req.frames[f].isShastaDark ? 2 : 0));
            std::memcpy(u->blackLevel4, req.blackLevel4, sizeof(u->blackLevel4));
            u->awbAndWhite[0] = req.awbGains[0];
            u->awbAndWhite[1] = req.awbGains[1];
            u->awbAndWhite[2] = req.awbGains[2];
            u->awbAndWhite[3] = req.whiteLevel;
            u->cropAndGain[0] = cropScaleX;
            u->cropAndGain[1] = cropScaleY;
            u->cropAndGain[2] = req.frames[f].gainMatch;
            u->cropAndGain[3] = effectiveSubpixelScale;
            u->noiseParams[0] = baseNoiseSigma;
            u->noiseParams[1] = shotNoiseScale;
            u->noiseParams[2] = 0.0f;
            u->noiseParams[3] = 0.0f;
            std::memcpy(u->flowPairs, req.frames[f].flowGrid, sizeof(u->flowPairs));
        }
        if (!accumUboBuf.coherent) {
            VkMappedMemoryRange r {VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, accumUboBuf.memory, 0, VK_WHOLE_SIZE};
            vkFlushMappedMemoryRanges(device_, 1, &r);
        }

        // Populate ResolveUbo for this strip
        {
            auto* r = reinterpret_cast<ResolveUboData*>(resolveUboBuf.mapped);
            r->dims[0] = req.rawWidth;
            r->dims[1] = req.rawHeight;
            r->dims[2] = outW;
            r->dims[3] = outH;
            r->stripInfo[0] = renderY0;
            r->stripInfo[1] = renderH;
            r->stripInfo[2] = req.sensorRotation;
            r->stripInfo[3] = req.mirrorX ? 1 : 0;
            r->cropAndGain[0] = cropScaleX;
            r->cropAndGain[1] = cropScaleY;
            r->cropAndGain[2] = req.rawGain;
            r->cropAndGain[3] = req.blackFloor;
            r->ccmCol0[0] = req.ccmColumnMajor[0]; r->ccmCol0[1] = req.ccmColumnMajor[1]; r->ccmCol0[2] = req.ccmColumnMajor[2]; r->ccmCol0[3] = 0.0f;
            r->ccmCol1[0] = req.ccmColumnMajor[3]; r->ccmCol1[1] = req.ccmColumnMajor[4]; r->ccmCol1[2] = req.ccmColumnMajor[5]; r->ccmCol1[3] = 0.0f;
            r->ccmCol2[0] = req.ccmColumnMajor[6]; r->ccmCol2[1] = req.ccmColumnMajor[7]; r->ccmCol2[2] = req.ccmColumnMajor[8]; r->ccmCol2[3] = 0.0f;
            r->gradeFlags[0] = req.grade.presetId;
            r->gradeFlags[1] = req.grade.skinGuard;
            r->gradeFlags[2] = applyCustomLutNow ? 1 : 0;
            r->gradeFlags[3] = lut3DGpuSize_;
            r->gradeA[0] = req.grade.presetIntensity;
            r->gradeA[1] = req.grade.tone;
            r->gradeA[2] = req.grade.warmth;
            r->gradeA[3] = req.grade.contrast;
            r->gradeB[0] = req.grade.saturation;
            r->gradeB[1] = req.grade.vibrance;
            r->gradeB[2] = req.grade.shadows;
            r->gradeB[3] = req.grade.highlights;
            r->gradeC[0] = req.grade.grain;
            r->gradeC[1] = req.grade.vignette;
            r->gradeC[2] = req.grade.timeSeed;
            r->gradeC[3] = applyCustomLutNow ? std::clamp(req.grade.lutIntensity, 0.0f, 1.0f) : 0.0f;
            r->presetLutInfo[0] = applyPresetLutNow ? 1 : 0;
            r->presetLutInfo[1] = presetLut3DGpuSize_;
            r->presetLutInfo[2] = isPureZero ? 1 : 0;
            r->presetLutInfo[3] = emitUltraHdr ? 1 : 0;
            r->gradeD[0] = req.grade.styleTone;
            r->gradeD[1] = req.grade.styleColor;
            r->gradeD[2] = req.grade.halation;
            r->gradeD[3] = outAspect;
            if (!resolveUboBuf.coherent) {
                VkMappedMemoryRange mr {VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, resolveUboBuf.memory, 0, VK_WHOLE_SIZE};
                vkFlushMappedMemoryRanges(device_, 1, &mr);
            }
        }

        const uint32_t gx = divUp(outW, 16);
        const uint32_t gyRender = divUp(renderH, 16);
        VkMemoryBarrier computeMemBar {};
        computeMemBar.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
        computeMemBar.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        computeMemBar.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;

        // Pass 2A: Staggered 4-frame Wronski Raw-Bayer Accumulation batches
        for (int fStart = 0; fStart < nFrames; fStart += kAccumBatchFrames) {
            const int fEnd = std::min(nFrames, fStart + kAccumBatchFrames);
            if (!beginCmd()) {
                cleanupAll();
                out.errorMsg = "beginCmd failed (strip " + std::to_string(sIdx) + " accum " + std::to_string(fStart) + ")";
                return out;
            }
            vkCmdBindPipeline(cmdBuf_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeAccum_);
            for (int f = fStart; f < fEnd; ++f) {
                vkCmdBindDescriptorSets(cmdBuf_, VK_PIPELINE_BIND_POINT_COMPUTE, plAccum_, 0, 1, &dsAccum[f], 0, nullptr);
                vkCmdDispatch(cmdBuf_, gx, gyRender, 1);
                if (f + 1 < fEnd) {
                    vkCmdPipelineBarrier(
                        cmdBuf_,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        0, 1, &computeMemBar, 0, nullptr, 0, nullptr);
                }
            }
            if (!submitAndWait()) {
                cleanupAll();
                out.errorMsg = "Strip " + std::to_string(sIdx) + " accum submit failed";
                return out;
            }
            std::this_thread::sleep_for(std::chrono::microseconds(1200));
        }

        // Pass 2B + 2C: Resolve+Grade+Dual3DLUT -> Chroma+LTM+PSF+Halation -> packed RGBA8+Gainmap outStripBuf
        if (!beginCmd()) {
            cleanupAll();
            out.errorMsg = "beginCmd failed (strip " + std::to_string(sIdx) + " finish)";
            return out;
        }

        cmdTransitionImage(
            gradedImg.image,
            (sIdx == 0) ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            VK_IMAGE_LAYOUT_GENERAL,
            (sIdx == 0) ? 0 : VK_ACCESS_SHADER_READ_BIT,
            VK_ACCESS_SHADER_WRITE_BIT,
            (sIdx == 0) ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

        vkCmdBindPipeline(cmdBuf_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeResolve_);
        vkCmdBindDescriptorSets(cmdBuf_, VK_PIPELINE_BIND_POINT_COMPUTE, plResolve_, 0, 1, &dsResolve, 0, nullptr);
        vkCmdDispatch(cmdBuf_, gx, gyRender, 1);

        cmdTransitionImage(
            gradedImg.image,
            VK_IMAGE_LAYOUT_GENERAL,
            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            VK_ACCESS_SHADER_WRITE_BIT,
            VK_ACCESS_SHADER_READ_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);

        FinishPushConsts fpc {};
        fpc.stripDims[0] = outW;
        fpc.stripDims[1] = renderH;
        fpc.stripDims[2] = padTop;
        fpc.stripDims[3] = yOutH;
        fpc.paramsA[0] = effectiveSubpixelScale;
        fpc.paramsA[1] = chromaStrength;
        fpc.paramsA[2] = lumaDenoise;
        fpc.paramsA[3] = sabreSharp;
        fpc.paramsB[0] = noiseFloor;
        fpc.paramsB[1] = hdrPlusLtm;
        fpc.paramsB[2] = req.isNightMode ? 1.0f : 0.0f;
        fpc.paramsB[3] = isLogPreset ? 0.0f : std::clamp(req.grade.halation, 0.0f, 1.0f);
        fpc.paramsC[0] = (isLogPreset || req.isPureZero) ? 0.0f : std::clamp(req.grade.skinSmoothFallback, 0.0f, 1.0f);
        fpc.paramsC[1] = (isLogPreset || req.isPureZero) ? 0.0f : std::clamp(req.grade.defringeStrength, 0.0f, 1.0f);
        fpc.paramsC[2] = 0.0f;
        fpc.paramsC[3] = 0.0f;

        vkCmdBindPipeline(cmdBuf_, VK_PIPELINE_BIND_POINT_COMPUTE, pipeFinish_);
        vkCmdBindDescriptorSets(cmdBuf_, VK_PIPELINE_BIND_POINT_COMPUTE, plFinish_, 0, 1, &dsFinish, 0, nullptr);
        vkCmdPushConstants(cmdBuf_, plFinish_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fpc), &fpc);
        vkCmdDispatch(cmdBuf_, gx, divUp(yOutH, 16), 1);

        VkBufferMemoryBarrier bufBar {};
        bufBar.sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
        bufBar.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        bufBar.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
        bufBar.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        bufBar.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        bufBar.buffer = outStripBuf.buffer;
        bufBar.offset = 0;
        bufBar.size = static_cast<VkDeviceSize>(outW) * static_cast<VkDeviceSize>(yOutH) * 4ULL;
        vkCmdPipelineBarrier(
            cmdBuf_,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_HOST_BIT,
            0, 0, nullptr, 1, &bufBar, 0, nullptr);

        if (!submitAndWait()) {
            cleanupAll();
            out.errorMsg = "Strip " + std::to_string(sIdx) + " Vulkan submit failed";
            return out;
        }

        if (!outStripBuf.coherent) {
            VkMappedMemoryRange mr {VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, nullptr, outStripBuf.memory, 0, VK_WHOLE_SIZE};
            vkInvalidateMappedMemoryRanges(device_, 1, &mr);
        }

        auto tJ0 = std::chrono::steady_clock::now();
        const auto* stripRgba = static_cast<const uint8_t*>(outStripBuf.mapped);
        accumulateThumbnailStrip(stripRgba, outW, outH, yOutStart, yOutH, out.thumbRgba160.data());
        if (emitUltraHdr) {
            accumulateGainmapStrip(stripRgba, outW, outH, yOutStart, yOutH, gainmapBuf.data(), gmW, gmH);
        }
        if (!jpegEnc.writeRgbaStrip(stripRgba, yOutH)) {
            cleanupAll();
            out.errorMsg = "StreamingJpegEncoder::writeRgbaStrip I/O error";
            return out;
        }
        auto tJ1 = std::chrono::steady_clock::now();
        jpegAccumMs += std::chrono::duration<double, std::milli>(tJ1 - tJ0).count();
    }

    auto tJEnd0 = std::chrono::steady_clock::now();
    bool finishOk = emitUltraHdr
        ? jpegEnc.finishWithUltraHdrGainmap(gainmapBuf.data(), gmW, gmH)
        : jpegEnc.finish();
    auto tJEnd1 = std::chrono::steady_clock::now();
    jpegAccumMs += std::chrono::duration<double, std::milli>(tJEnd1 - tJEnd0).count();

    auto tVkEnd = std::chrono::steady_clock::now();
    double totalMs = std::chrono::duration<double, std::milli>(tVkEnd - tVkStart).count();

    cleanupAll();

    if (!finishOk) {
        out.errorMsg = "StreamingJpegEncoder::finish failed";
        return out;
    }

    out.ok = true;
    out.outWidth = outW;
    out.outHeight = outH;
    out.jpegBytes = jpegEnc.bytesWritten();
    out.jpegDurationMs = jpegAccumMs;
    out.vkDurationMs = std::max(0.0, totalMs - jpegAccumMs);
    out.zeroCopyAhbFrames = zeroCopyCount;
    out.totalFrames = nFrames;
    out.usedCustomLut = applyCustomLutNow || applyPresetLutNow;
    out.wroteUltraHdr = jpegEnc.wroteUltraHdr();

    __android_log_print(
        ANDROID_LOG_INFO, kVkTag,
        "Vulkan 1.3 Compute Saved %dx%d (%llu KB Q98 4:4:4%s) | frames=%d (AHB-ZeroCopy=%d) | night=%d longExp=%d zero=%d lut=%d/%d | vk=%.1fms jpeg=%.1fms",
        outW, outH, static_cast<unsigned long long>(out.jpegBytes / 1024ULL),
        out.wroteUltraHdr ? " UltraHDR" : "",
        nFrames, zeroCopyCount, req.isNightMode ? 1 : 0, req.isLongExposure ? 1 : 0,
        isPureZero ? 1 : 0, applyPresetLutNow ? 1 : 0, applyCustomLutNow ? 1 : 0,
        out.vkDurationMs, out.jpegDurationMs);
    return out;
}

} // namespace lumapro
