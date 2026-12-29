#pragma once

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
    float presetIntensity = 0.85f;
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
    int sensorRotation = 90;
    bool mirrorX = false;
    float zoomRatio = 1.0f;
    float upscaleFactor = 2.0f;
    int jpegQuality = 98;
    int outFd = -1;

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
     * Uploads or clears a persistent 3D .cube LUT (17/33/65-cube packed RGB8) as a hardware-filtered
     * VK_IMAGE_TYPE_3D (VK_FORMAT_R8G8B8A8_UNORM) texture on Mali-G720 for 03_hdr_resolve_grade.comp.
     */
    void setCustomLut3D(int size, const uint8_t* rgbBytes, size_t rgbByteCount);
    bool hasCustomLut();

    /**
     * Develops a multi-frame RAW16 burst entirely on Vulkan 1.3 Compute (importing AHardwareBuffers
     * zero-copy as VK_FORMAT_R16_UINT VkImages) and streams Q98 4:4:4 JPEG directly to `req.outFd`.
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
    bool syncCustomLut3DUnlocked();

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
