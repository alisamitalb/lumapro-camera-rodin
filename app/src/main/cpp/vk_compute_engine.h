#pragma once

#include "jpeg_encoder.h"
#include "neon_align.h"

#include <android/hardware_buffer.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace lumapro {

struct VkRawFrameInput {
    AHardwareBuffer* ahb = nullptr;         // Unlocked DMA-BUF AHardwareBuffer for zero-copy VK_FORMAT_R16_UINT import
    const uint16_t* cpuFallbackPtr = nullptr; // Used ONLY if AHB zero-copy import is unsupported on a device
    int rowStridePixels = 0;
    float flowGrid[kAlignTileCount * 2] = {};
    float gainMatch = 1.0f;
    bool isReference = false;
    bool isShastaDark = false;
};

struct VkGradeParams {
    int presetId = 0;
    float presetIntensity = 0.90f;
    int skinGuard = 0;
    float denoise = 0.15f;
    float sharpness = 0.0f;
    float tone = 0.0f;
    float warmth = 0.0f;
    float contrast = 0.0f;
    float saturation = 0.0f;
    float vibrance = 0.0f;
    float shadows = 0.0f;
    float highlights = 0.0f;
    float grain = 0.0f;
    float vignette = 0.0f;
    float timeSeed = 1.0f;
    bool applyCustomLut = false;
    float lutIntensity = 0.0f;
    // Phase 5B: 2D Photographic Styles, Optical Halation, Preset 33^3 LUT & Optical Acutance Scale
    float styleTone = 0.0f;
    float styleColor = 0.0f;
    float halation = 0.0f;
    float opticalSharpnessScale = 1.0f;
    bool applyPresetLut = false;
    // Phase 5C: Lightweight edge-preserving bilateral skin-smooth fallback (strictly 0.0f by default!)
    float skinSmoothFallback = 0.0f;
    // Stabilization Audit: explicit 4-tier HDR LTM strength, EV/Manual exposure bias, and lateral-CA defringe
    float hdrLtmStrength = 0.72f;
    float evBiasGainMul = 1.0f;      // < 0.0f sentinel = Manual ISO/Shutter (bypass auto-exposure fight)
    float defringeStrength = 0.55f;
};

struct VkDevelopRequest {
    int rawWidth = 0;
    int rawHeight = 0;
    int cfaPattern = 3;
    float blackLevel4[4] = {64.0f, 64.0f, 64.0f, 64.0f};
    float whiteLevel = 1023.0f;
    float awbGains[3] = {1.0f, 1.0f, 1.0f};
    float ccmColumnMajor[9] = {1,0,0, 0,1,0, 0,0,1};
    int lscCols = 1;
    int lscRows = 1;
    const float* lscRgba = nullptr;

    float rawGain = 1.5f;
    float blackFloor = 0.003f;
    int iso = 200;
    bool hdrPlusEnhanced = true;
    bool isNightMode = false;
    bool isLongExposure = false;
    bool isPureZero = false;
    bool ultraHdrEnabled = true;
    int sensorRotation = 90;
    bool mirrorX = false;
    float zoomRatio = 1.0f;
    float upscaleFactor = 2.0f;
    int jpegQuality = 98;
    int outFd = -1;

    bool hasExif = false;
    JpegExifInfo exif;

    VkGradeParams grade;
    std::vector<VkRawFrameInput> frames;
};

struct VkDevelopOutput {
    bool ok = false;
    int outWidth = 0;
    int outHeight = 0;
    size_t jpegBytes = 0;
    double vkDurationMs = 0.0;
    double jpegDurationMs = 0.0;
    int zeroCopyAhbFrames = 0;
    int totalFrames = 0;
    bool usedCustomLut = false;
    bool wroteUltraHdr = false;
    std::vector<uint8_t> thumbRgba160; // 160 * 160 * 4 bytes
    std::string errorMsg;
};

class VulkanComputeEngine {
public:
    static VulkanComputeEngine& instance();

    bool ensureInitialized();
    bool isAvailable();
    std::string deviceSummary();

    /**
     * Uploads or clears a persistent user custom 3D .cube LUT (binding 5) on Mali-G720.
     */
    void setCustomLut3D(int size, const uint8_t* rgbBytes, size_t rgbByteCount);
    bool hasCustomLut();

    /**
     * Uploads or clears a built-in baked 33x33x33 camera/film preset 3D .cube LUT (binding 6)
     * for Leica Authentic/Vibrant/BW/HC, ZEL, iPhone Pro, Sony S-Cinetone, Kodak Portra, Fuji Chrome.
     */
    void setPresetLut3D(int size, const uint8_t* rgbBytes, size_t rgbByteCount);
    bool hasPresetLut();

    /**
     * Develops a multi-frame RAW16 burst entirely on Vulkan 1.3 Compute (importing AHardwareBuffers
     * zero-copy as VK_FORMAT_R16_UINT VkImages) and streams Q98 4:4:4 JPEG (optional Ultra HDR Gain Map)
     * directly to `req.outFd`.
     */
    VkDevelopOutput developSabreBurstToJpegFd(const VkDevelopRequest& req);

    ~VulkanComputeEngine();

private:
    VulkanComputeEngine() = default;
    VulkanComputeEngine(const VulkanComputeEngine&) = delete;
    VulkanComputeEngine& operator=(const VulkanComputeEngine&) = delete;

    struct ImageAlloc {
        VkImage image = VK_NULL_HANDLE;
        VkDeviceMemory memory = VK_NULL_HANDLE;
        VkImageView view = VK_NULL_HANDLE;
        bool isExternalAhb = false;
    };

    struct BufferAlloc {
        VkBuffer buffer = VK_NULL_HANDLE;
        VkDeviceMemory memory = VK_NULL_HANDLE;
        void* mapped = nullptr;
        VkDeviceSize size = 0;
        bool coherent = true;
    };

    bool initUnlocked();
    void destroyUnlocked();

    int32_t findMemoryType(uint32_t typeBits, VkMemoryPropertyFlags required, VkMemoryPropertyFlags preferred = 0) const;
    bool createImage2D(
        uint32_t width, uint32_t height, VkFormat format, VkImageUsageFlags usage,
        ImageAlloc& out);
    bool createImage3D(
        uint32_t size, VkFormat format, VkImageUsageFlags usage,
        ImageAlloc& out);
    void destroyImage(ImageAlloc& img);

    bool createBuffer(
        VkDeviceSize size, VkBufferUsageFlags usage, VkMemoryPropertyFlags props,
        bool mapPersistent, BufferAlloc& out);
    void destroyBuffer(BufferAlloc& buf);

    bool importAhbOrStageRaw16(
        const VkRawFrameInput& frame,
        int width,
        int height,
        ImageAlloc& outImg,
        bool& usedZeroCopyAhb);

    bool uploadLscImage(int cols, int rows, const float* rgba, ImageAlloc& outImg);
    bool syncLutSlotUnlocked(
        ImageAlloc& gpuImg, int& gpuSize,
        int pendingSize, const std::vector<uint8_t>& pendingRgba,
        bool hasPending, bool& dirtyFlag);
    bool syncCustomLut3DUnlocked();
    bool syncPresetLut3DUnlocked();

    bool beginCmd();
    bool submitAndWait();
    void cmdTransitionImage(
        VkImage img,
        VkImageLayout oldLayout,
        VkImageLayout newLayout,
        VkAccessFlags srcAccess,
        VkAccessFlags dstAccess,
        VkPipelineStageFlags srcStage,
        VkPipelineStageFlags dstStage,
        uint32_t srcQueueFamily = VK_QUEUE_FAMILY_IGNORED,
        uint32_t dstQueueFamily = VK_QUEUE_FAMILY_IGNORED);

    std::mutex mtx_;
    bool initAttempted_ = false;
    bool ready_ = false;
    std::string initError_;
    std::string deviceName_;

    VkInstance vkInstance_ = VK_NULL_HANDLE;
    VkPhysicalDevice physDevice_ = VK_NULL_HANDLE;
    VkPhysicalDeviceMemoryProperties memProps_ {};
    VkDevice device_ = VK_NULL_HANDLE;
    uint32_t computeQueueFamily_ = 0;
    uint32_t computeQueueIndex_ = 0;
    uint32_t computeQueueCount_ = 1;
    bool usingLowGlobalPriority_ = false;
    VkQueue computeQueue_ = VK_NULL_HANDLE;
    VkCommandPool cmdPool_ = VK_NULL_HANDLE;
    VkCommandBuffer cmdBuf_ = VK_NULL_HANDLE;
    VkFence fence_ = VK_NULL_HANDLE;

    bool hasExternalAhb_ = false;
    bool hasQueueFamilyForeign_ = false;
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID pfnGetAhbProps_ = nullptr;

    VkSampler linearSampler_ = VK_NULL_HANDLE;
    VkSampler nearestSampler_ = VK_NULL_HANDLE;

    ImageAlloc lut3DImg_;
    int lut3DGpuSize_ = 0;
    int pendingLutSize_ = 0;
    std::vector<uint8_t> pendingLutRgba_;
    bool lutDirty_ = true;
    bool hasCustomLut_ = false;

    ImageAlloc presetLut3DImg_;
    int presetLut3DGpuSize_ = 0;
    int pendingPresetLutSize_ = 0;
    std::vector<uint8_t> pendingPresetLutRgba_;
    bool presetLutDirty_ = true;
    bool hasPresetLut_ = false;

    VkDescriptorSetLayout dslDemosaic_ = VK_NULL_HANDLE;
    VkPipelineLayout plDemosaic_ = VK_NULL_HANDLE;
    VkPipeline pipeDemosaic_ = VK_NULL_HANDLE;

    VkDescriptorSetLayout dslAccum_ = VK_NULL_HANDLE;
    VkPipelineLayout plAccum_ = VK_NULL_HANDLE;
    VkPipeline pipeAccum_ = VK_NULL_HANDLE;

    VkDescriptorSetLayout dslResolve_ = VK_NULL_HANDLE;
    VkPipelineLayout plResolve_ = VK_NULL_HANDLE;
    VkPipeline pipeResolve_ = VK_NULL_HANDLE;

    VkDescriptorSetLayout dslFinish_ = VK_NULL_HANDLE;
    VkPipelineLayout plFinish_ = VK_NULL_HANDLE;
    VkPipeline pipeFinish_ = VK_NULL_HANDLE;
};

} // namespace lumapro
