#pragma once

#include <cstdint>
#include <string>

namespace lumapro {

struct VulkanProbeReport {
    bool available = false;
    std::string deviceName;
    uint32_t apiVersion = 0;
    uint32_t driverVersion = 0;
    uint32_t vendorId = 0;
    uint32_t deviceId = 0;
    int32_t computeQueueFamily = -1;
    uint32_t computeQueueCount = 0;
    uint32_t maxComputeSharedMemorySize = 0;
    uint32_t maxComputeWorkGroupInvocations = 0;
    uint32_t maxComputeWorkGroupSize[3] = {0, 0, 0};
    uint32_t maxStorageBufferRange = 0;

    bool hasShaderFloat16 = false;
    bool hasShaderInt8 = false;
    bool hasStorageBuffer16Bit = false;
    bool hasExternalMemoryAhb = false;
    bool hasSamplerYcbcr = false;
    bool hasQueueFamilyForeign = false;

    bool ahbBlobImportOk = false;
    uint64_t ahbBlobAllocSize = 0;
    uint32_t ahbBlobMemTypeBits = 0;

    bool ahbRaw16ImportOk = false;
    uint64_t ahbRaw16AllocSize = 0;
    uint32_t ahbRaw16MemTypeBits = 0;
    uint32_t ahbRaw16VkFormat = 0;
    uint64_t ahbRaw16ExternalFormat = 0;

    std::string errorNote;

    std::string formatSummaryLine() const;
    std::string formatMultilineReport() const;
};

VulkanProbeReport probeVulkanComputeDevice();

} // namespace lumapro
