#include "vk_device_probe.h"

#include <android/api-level.h>
#include <android/hardware_buffer.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>

#include <cstdio>
#include <cstring>
#include <vector>

namespace lumapro {

namespace {

constexpr uint32_t kHalPixelFormatRaw16 = 0x20;
constexpr uint64_t kUsageGpuDataBuffer = 1ULL << 24;

bool hasExtension(const std::vector<VkExtensionProperties>& exts, const char* name) {
    for (const auto& e : exts) {
        if (std::strcmp(e.extensionName, name) == 0) return true;
    }
    return false;
}

std::string decodeVkVersion(uint32_t v) {
    char buf[48];
    std::snprintf(buf, sizeof(buf), "%u.%u.%u",
                  VK_API_VERSION_MAJOR(v), VK_API_VERSION_MINOR(v), VK_API_VERSION_PATCH(v));
    return std::string(buf);
}

} // namespace

std::string VulkanProbeReport::formatSummaryLine() const {
    if (!available) {
        return "Native VK: unavailable (" + errorNote + ")";
    }
    char buf[256];
    std::snprintf(
        buf, sizeof(buf),
        "%s · VK %s · Shared=%uKB · FP16=%d · 16bSSBO=%d · AHBExt=%d (BLOB=%d, RAW16=%d)",
        deviceName.c_str(),
        decodeVkVersion(apiVersion).c_str(),
        maxComputeSharedMemorySize / 1024U,
        hasShaderFloat16 ? 1 : 0,
        hasStorageBuffer16Bit ? 1 : 0,
        hasExternalMemoryAhb ? 1 : 0,
        ahbBlobImportOk ? 1 : 0,
        ahbRaw16ImportOk ? 1 : 0);
    return std::string(buf);
}

std::string VulkanProbeReport::formatMultilineReport() const {
    char buf[1536];
    if (!available) {
        std::snprintf(buf, sizeof(buf),
                      "Native Vulkan 1.3 Probe : FAILED (%s)\n",
                      errorNote.c_str());
        return std::string(buf);
    }
    std::snprintf(
        buf, sizeof(buf),
        "Native Vulkan 1.3 Probe : %s (vendor=0x%04x, device=0x%04x, driver=0x%x)\n"
        "  API / Compute Queue   : VK %s (0x%x), queueFamily=%d (count=%u)\n"
        "  Compute Limits        : sharedMem=%u B (%u KB), maxInvocations=%u, wgSize=[%u,%u,%u], maxSSBO=%u MB\n"
        "  Shader Features       : float16=%s, int8=%s, storageBuffer16Bit=%s\n"
        "  Android AHB Exts      : externalMemoryAHB=%s, samplerYcbcr=%s, queueFamilyForeign=%s\n"
        "  AHB Import Smoke Test : BLOB(GPU_DATA_BUFFER)=%s (size=%llu, memBits=0x%x) | "
        "RAW16(GPU_SAMPLED)=%s (size=%llu, memBits=0x%x, vkFmt=%u, extFmt=%llu)\n",
        deviceName.c_str(), vendorId, deviceId, driverVersion,
        decodeVkVersion(apiVersion).c_str(), apiVersion, computeQueueFamily, computeQueueCount,
        maxComputeSharedMemorySize, maxComputeSharedMemorySize / 1024U,
        maxComputeWorkGroupInvocations,
        maxComputeWorkGroupSize[0], maxComputeWorkGroupSize[1], maxComputeWorkGroupSize[2],
        maxStorageBufferRange / (1024U * 1024U),
        hasShaderFloat16 ? "true" : "false",
        hasShaderInt8 ? "true" : "false",
        hasStorageBuffer16Bit ? "true" : "false",
        hasExternalMemoryAhb ? "true" : "false",
        hasSamplerYcbcr ? "true" : "false",
        hasQueueFamilyForeign ? "true" : "false",
        ahbBlobImportOk ? "OK" : "FAIL",
        static_cast<unsigned long long>(ahbBlobAllocSize), ahbBlobMemTypeBits,
        ahbRaw16ImportOk ? "OK" : "FAIL",
        static_cast<unsigned long long>(ahbRaw16AllocSize), ahbRaw16MemTypeBits,
        ahbRaw16VkFormat, static_cast<unsigned long long>(ahbRaw16ExternalFormat));
    return std::string(buf);
}

VulkanProbeReport probeVulkanComputeDevice() {
    VulkanProbeReport rep;

    uint32_t instanceVersion = VK_API_VERSION_1_0;
    auto pfnEnumVer = reinterpret_cast<PFN_vkEnumerateInstanceVersion>(
        vkGetInstanceProcAddr(nullptr, "vkEnumerateInstanceVersion"));
    if (pfnEnumVer) {
        pfnEnumVer(&instanceVersion);
    }

    VkApplicationInfo appInfo {};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "LumaProNativeProbe";
    appInfo.applicationVersion = VK_MAKE_API_VERSION(0, 13, 7, 0);
    appInfo.pEngineName = "LumaProEngine";
    appInfo.engineVersion = VK_MAKE_API_VERSION(0, 2, 0, 0);
    appInfo.apiVersion = (instanceVersion >= VK_API_VERSION_1_1) ? instanceVersion : VK_API_VERSION_1_0;

    VkInstanceCreateInfo instCi {};
    instCi.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instCi.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult res = vkCreateInstance(&instCi, nullptr, &instance);
    if (res != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        rep.errorNote = "vkCreateInstance failed rc=" + std::to_string(static_cast<int>(res));
        return rep;
    }

    uint32_t devCount = 0;
    vkEnumeratePhysicalDevices(instance, &devCount, nullptr);
    if (devCount == 0) {
        vkDestroyInstance(instance, nullptr);
        rep.errorNote = "No VkPhysicalDevice found";
        return rep;
    }

    std::vector<VkPhysicalDevice> devs(devCount);
    vkEnumeratePhysicalDevices(instance, &devCount, devs.data());

    VkPhysicalDevice chosen = devs[0];
    for (VkPhysicalDevice d : devs) {
        VkPhysicalDeviceProperties p {};
        vkGetPhysicalDeviceProperties(d, &p);
        if (p.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU ||
            p.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
            chosen = d;
            break;
        }
    }

    VkPhysicalDeviceProperties props {};
    vkGetPhysicalDeviceProperties(chosen, &props);
    rep.available = true;
    rep.deviceName = props.deviceName;
    rep.apiVersion = props.apiVersion;
    rep.driverVersion = props.driverVersion;
    rep.vendorId = props.vendorID;
    rep.deviceId = props.deviceID;
    rep.maxComputeSharedMemorySize = props.limits.maxComputeSharedMemorySize;
    rep.maxComputeWorkGroupInvocations = props.limits.maxComputeWorkGroupInvocations;
    rep.maxComputeWorkGroupSize[0] = props.limits.maxComputeWorkGroupSize[0];
    rep.maxComputeWorkGroupSize[1] = props.limits.maxComputeWorkGroupSize[1];
    rep.maxComputeWorkGroupSize[2] = props.limits.maxComputeWorkGroupSize[2];
    rep.maxStorageBufferRange = props.limits.maxStorageBufferRange;

    // Query compute queue family
    uint32_t qfCount = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(chosen, &qfCount, nullptr);
    std::vector<VkQueueFamilyProperties> qfs(qfCount);
    vkGetPhysicalDeviceQueueFamilyProperties(chosen, &qfCount, qfs.data());
    for (uint32_t i = 0; i < qfCount; ++i) {
        if ((qfs[i].queueFlags & VK_QUEUE_COMPUTE_BIT) != 0) {
            if (rep.computeQueueFamily < 0 ||
                (qfs[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) == 0) {
                rep.computeQueueFamily = static_cast<int32_t>(i);
                rep.computeQueueCount = qfs[i].queueCount;
            }
        }
    }

    // Query device extensions
    uint32_t extCount = 0;
    vkEnumerateDeviceExtensionProperties(chosen, nullptr, &extCount, nullptr);
    std::vector<VkExtensionProperties> exts(extCount);
    vkEnumerateDeviceExtensionProperties(chosen, nullptr, &extCount, exts.data());

    rep.hasExternalMemoryAhb = hasExtension(exts, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME);
    rep.hasSamplerYcbcr = hasExtension(exts, VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME) ||
                          (props.apiVersion >= VK_API_VERSION_1_1);
    rep.hasQueueFamilyForeign = hasExtension(exts, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME);

    // Query 16-bit storage & FP16 shader features (Vulkan 1.1+)
    if (props.apiVersion >= VK_API_VERSION_1_1) {
        auto pfnGetFeat2 = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(
            vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceFeatures2"));
        if (pfnGetFeat2) {
            VkPhysicalDevice16BitStorageFeatures storage16 {};
            storage16.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES;

            VkPhysicalDeviceShaderFloat16Int8Features fp16 {};
            fp16.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES;
            fp16.pNext = &storage16;

            VkPhysicalDeviceFeatures2 feat2 {};
            feat2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
            feat2.pNext = &fp16;

            pfnGetFeat2(chosen, &feat2);
            rep.hasShaderFloat16 = (fp16.shaderFloat16 == VK_TRUE);
            rep.hasShaderInt8 = (fp16.shaderInt8 == VK_TRUE);
            rep.hasStorageBuffer16Bit = (storage16.storageBuffer16BitAccess == VK_TRUE);
        }
    }

    // Live zero-copy AHardwareBuffer import smoke test on Mali-G720
    if (rep.hasExternalMemoryAhb && rep.computeQueueFamily >= 0) {
        float prio = 1.0f;
        VkDeviceQueueCreateInfo qci {};
        qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qci.queueFamilyIndex = static_cast<uint32_t>(rep.computeQueueFamily);
        qci.queueCount = 1;
        qci.pQueuePriorities = &prio;

        std::vector<const char*> reqExts;
        reqExts.push_back(VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME);
        if (hasExtension(exts, VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME)) {
            reqExts.push_back(VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME);
        }
        if (hasExtension(exts, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME)) {
            reqExts.push_back(VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME);
        }

        VkDeviceCreateInfo dci {};
        dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        dci.queueCreateInfoCount = 1;
        dci.pQueueCreateInfos = &qci;
        dci.enabledExtensionCount = static_cast<uint32_t>(reqExts.size());
        dci.ppEnabledExtensionNames = reqExts.data();

        VkDevice vkDev = VK_NULL_HANDLE;
        if (vkCreateDevice(chosen, &dci, nullptr, &vkDev) == VK_SUCCESS && vkDev != VK_NULL_HANDLE) {
            auto pfnGetAhbProps = reinterpret_cast<PFN_vkGetAndroidHardwareBufferPropertiesANDROID>(
                vkGetDeviceProcAddr(vkDev, "vkGetAndroidHardwareBufferPropertiesANDROID"));

            if (pfnGetAhbProps) {
                const int apiLevel = android_get_device_api_level();

                // Test A: BLOB + GPU_DATA_BUFFER (zero-copy Vulkan Storage Buffer target)
                if (apiLevel >= 29) {
                    AHardwareBuffer_Desc blobDesc {};
                    blobDesc.width = 4096;
                    blobDesc.height = 1;
                    blobDesc.layers = 1;
                    blobDesc.format = AHARDWAREBUFFER_FORMAT_BLOB;
                    blobDesc.usage = AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | kUsageGpuDataBuffer;

                    AHardwareBuffer* blobBuf = nullptr;
                    if (AHardwareBuffer_allocate(&blobDesc, &blobBuf) == 0 && blobBuf != nullptr) {
                        VkAndroidHardwareBufferPropertiesANDROID ahbProps {};
                        ahbProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
                        if (pfnGetAhbProps(vkDev, blobBuf, &ahbProps) == VK_SUCCESS && ahbProps.allocationSize > 0) {
                            rep.ahbBlobImportOk = true;
                            rep.ahbBlobAllocSize = ahbProps.allocationSize;
                            rep.ahbBlobMemTypeBits = ahbProps.memoryTypeBits;
                        }
                        AHardwareBuffer_release(blobBuf);
                    }
                }

                // Test B: RAW16 (0x20) + GPU_SAMPLED_IMAGE (actual AImageReader RAW16 DMA-BUF)
                {
                    AHardwareBuffer_Desc rawDesc {};
                    rawDesc.width = 64;
                    rawDesc.height = 64;
                    rawDesc.layers = 1;
                    rawDesc.format = kHalPixelFormatRaw16;
                    rawDesc.usage = AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;

                    AHardwareBuffer* rawBuf = nullptr;
                    if (AHardwareBuffer_allocate(&rawDesc, &rawBuf) == 0 && rawBuf != nullptr) {
                        VkAndroidHardwareBufferFormatPropertiesANDROID fmtProps {};
                        fmtProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID;

                        VkAndroidHardwareBufferPropertiesANDROID ahbProps {};
                        ahbProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
                        ahbProps.pNext = &fmtProps;

                        if (pfnGetAhbProps(vkDev, rawBuf, &ahbProps) == VK_SUCCESS && ahbProps.allocationSize > 0) {
                            rep.ahbRaw16ImportOk = true;
                            rep.ahbRaw16AllocSize = ahbProps.allocationSize;
                            rep.ahbRaw16MemTypeBits = ahbProps.memoryTypeBits;
                            rep.ahbRaw16VkFormat = static_cast<uint32_t>(fmtProps.format);
                            rep.ahbRaw16ExternalFormat = fmtProps.externalFormat;
                        }
                        AHardwareBuffer_release(rawBuf);
                    }
                }
            }
            vkDestroyDevice(vkDev, nullptr);
        }
    }

    vkDestroyInstance(instance, nullptr);
    return rep;
}

} // namespace lumapro
