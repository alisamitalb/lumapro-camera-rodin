#include "neon_align.h"
#include "raw_ring_buffer.h"
#include "vk_compute_engine.h"
#include "vk_device_probe.h"

#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <cstring>
#include <memory>
#include <mutex>
#include <unordered_map>

namespace {

JavaVM* gJavaVm = nullptr;

struct RingHandleEntry {
    std::shared_ptr<lumapro::NativeRawRing> ring;
    jobject callbackGlobalRef = nullptr;
    jmethodID onFrameMethod = nullptr;
};

std::mutex gHandleMutex;
jlong gNextHandleId = 1;
std::unordered_map<jlong, std::shared_ptr<RingHandleEntry>> gRingHandles;

std::shared_ptr<RingHandleEntry> lookupHandle(jlong handle) {
    std::lock_guard<std::mutex> lock(gHandleMutex);
    auto it = gRingHandles.find(handle);
    if (it == gRingHandles.end()) return nullptr;
    return it->second;
}

void invokeKotlinFrameCallback(
    const std::weak_ptr<RingHandleEntry>& weakEntry,
    int receivedCount,
    int keptCount,
    int targetCount) {
    auto entry = weakEntry.lock();
    if (!entry || !entry->callbackGlobalRef || !entry->onFrameMethod || !gJavaVm) return;

    JNIEnv* env = nullptr;
    bool attachedHere = false;
    jint getEnvRc = gJavaVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (getEnvRc == JNI_EDETACHED) {
        JavaVMAttachArgs args {};
        args.version = JNI_VERSION_1_6;
        args.name = "LumaRawRingCb";
        args.group = nullptr;
        if (gJavaVm->AttachCurrentThread(&env, &args) == JNI_OK) {
            attachedHere = true;
        } else {
            return;
        }
    } else if (getEnvRc != JNI_OK || !env) {
        return;
    }

    env->CallVoidMethod(
        entry->callbackGlobalRef,
        entry->onFrameMethod,
        static_cast<jint>(receivedCount),
        static_cast<jint>(keptCount),
        static_cast<jint>(targetCount));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }

    if (attachedHere) {
        gJavaVm->DetachCurrentThread();
    }
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    gJavaVm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeProbeVulkanSummary(JNIEnv* env, jclass) {
    auto rep = lumapro::probeVulkanComputeDevice();
    return env->NewStringUTF(rep.formatSummaryLine().c_str());
}

JNIEXPORT jstring JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeProbeVulkanFullReport(JNIEnv* env, jclass) {
    auto rep = lumapro::probeVulkanComputeDevice();
    return env->NewStringUTF(rep.formatMultilineReport().c_str());
}

JNIEXPORT jlong JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeCreateRawRing(
    JNIEnv* env,
    jclass,
    jint width,
    jint height,
    jint desiredMaxImages,
    jobject frameListener) {
    auto entry = std::make_shared<RingHandleEntry>();
    if (frameListener != nullptr) {
        jclass cls = env->GetObjectClass(frameListener);
        jmethodID mid = env->GetMethodID(cls, "onNativeFrameReceived", "(III)V");
        env->DeleteLocalRef(cls);
        if (mid != nullptr) {
            entry->callbackGlobalRef = env->NewGlobalRef(frameListener);
            entry->onFrameMethod = mid;
        }
    }

    std::weak_ptr<RingHandleEntry> weakEntry = entry;
    auto ring = lumapro::NativeRawRing::create(
        width,
        height,
        desiredMaxImages,
        [weakEntry](int receivedCount, int keptCount, int targetCount) {
            invokeKotlinFrameCallback(weakEntry, receivedCount, keptCount, targetCount);
        });

    if (!ring) {
        if (entry->callbackGlobalRef) {
            env->DeleteGlobalRef(entry->callbackGlobalRef);
            entry->callbackGlobalRef = nullptr;
        }
        return 0L;
    }

    entry->ring = std::move(ring);

    std::lock_guard<std::mutex> lock(gHandleMutex);
    jlong handleId = gNextHandleId++;
    gRingHandles.emplace(handleId, std::move(entry));
    return handleId;
}

JNIEXPORT jobject JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeGetRingSurface(
    JNIEnv* env,
    jclass,
    jlong handle) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring || !entry->ring->getWindow()) return nullptr;
    return ANativeWindow_toSurface(env, entry->ring->getWindow());
}

JNIEXPORT jstring JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeGetRingInfoSummary(
    JNIEnv* env,
    jclass,
    jlong handle) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return env->NewStringUTF("Ring inactive");
    auto info = entry->ring->info();
    char buf[256];
    std::snprintf(
        buf, sizeof(buf),
        "RAW16 %dx%d · slots=%d (pinMax=%d) · %s",
        info.width, info.height, info.maxImages, info.maxPinnedSlots, info.usageLabel.c_str());
    return env->NewStringUTF(buf);
}

JNIEXPORT void JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeSetZslPreBuffer(
    JNIEnv*,
    jclass,
    jlong handle,
    jboolean enabled,
    jint cfaPattern,
    jint maxSlots) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return;
    entry->ring->setZslPreBuffer(enabled == JNI_TRUE, cfaPattern, maxSlots);
}

JNIEXPORT jint JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeGetZslBufferedCount(
    JNIEnv*,
    jclass,
    jlong handle) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return 0;
    return entry->ring->getZslBufferedCount();
}

JNIEXPORT jboolean JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeStartBurst(
    JNIEnv*,
    jclass,
    jlong handle,
    jint targetCount,
    jboolean usesShasta,
    jboolean isNightMode,
    jint cfaPattern,
    jfloat blackLevel,
    jfloat whiteLevel,
    jboolean hdrPlusEnhanced,
    jint fallbackIso,
    jlong fallbackExpNs,
    jboolean useZslPreBuffer,
    jboolean isLongExposure,
    jboolean isPureZero) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return JNI_FALSE;
    bool ok = entry->ring->startBurst(
        targetCount,
        usesShasta == JNI_TRUE,
        isNightMode == JNI_TRUE,
        cfaPattern,
        blackLevel,
        whiteLevel,
        hdrPlusEnhanced == JNI_TRUE,
        fallbackIso,
        fallbackExpNs,
        useZslPreBuffer == JNI_TRUE,
        isLongExposure == JNI_TRUE,
        isPureZero == JNI_TRUE);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeCancelBurst(
    JNIEnv*,
    jclass,
    jlong handle) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return;
    entry->ring->cancelBurst();
}

JNIEXPORT void JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeAttachCaptureResult(
    JNIEnv*,
    jclass,
    jlong handle,
    jlong timestampNs,
    jint iso,
    jlong exposureNs,
    jboolean forceShastaDark) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return;
    entry->ring->attachCaptureResult(timestampNs, iso, exposureNs, forceShastaDark == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeGetBurstReceivedCount(
    JNIEnv*,
    jclass,
    jlong handle) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return 0;
    return entry->ring->getBurstReceivedCount();
}

JNIEXPORT jboolean JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeIsVulkanComputeReady(JNIEnv*, jclass) {
    return lumapro::VulkanComputeEngine::instance().isAvailable() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeGetVulkanEngineSummary(JNIEnv* env, jclass) {
    std::string s = lumapro::VulkanComputeEngine::instance().deviceSummary();
    return env->NewStringUTF(s.c_str());
}

JNIEXPORT void JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeSetVulkanCustomLut3D(
    JNIEnv* env,
    jclass,
    jint size,
    jbyteArray rgbBytesArr) {
    if (size < 2 || rgbBytesArr == nullptr) {
        lumapro::VulkanComputeEngine::instance().setCustomLut3D(0, nullptr, 0);
        return;
    }
    jsize len = env->GetArrayLength(rgbBytesArr);
    if (len <= 0) {
        lumapro::VulkanComputeEngine::instance().setCustomLut3D(0, nullptr, 0);
        return;
    }
    std::vector<uint8_t> copy(static_cast<size_t>(len));
    env->GetByteArrayRegion(rgbBytesArr, 0, len, reinterpret_cast<jbyte*>(copy.data()));
    lumapro::VulkanComputeEngine::instance().setCustomLut3D(size, copy.data(), copy.size());
}

JNIEXPORT void JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeSetVulkanPresetLut3D(
    JNIEnv* env,
    jclass,
    jint size,
    jbyteArray rgbBytesArr) {
    if (size < 2 || rgbBytesArr == nullptr) {
        lumapro::VulkanComputeEngine::instance().setPresetLut3D(0, nullptr, 0);
        return;
    }
    jsize len = env->GetArrayLength(rgbBytesArr);
    if (len <= 0) {
        lumapro::VulkanComputeEngine::instance().setPresetLut3D(0, nullptr, 0);
        return;
    }
    std::vector<uint8_t> copy(static_cast<size_t>(len));
    env->GetByteArrayRegion(rgbBytesArr, 0, len, reinterpret_cast<jbyte*>(copy.data()));
    lumapro::VulkanComputeEngine::instance().setPresetLut3D(size, copy.data(), copy.size());
}

JNIEXPORT jlong JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeDetachBurst(
    JNIEnv*,
    jclass,
    jlong handle) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return 0L;
    return static_cast<jlong>(entry->ring->detachActiveBurst());
}

JNIEXPORT void JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeDiscardDetachedBurst(
    JNIEnv*,
    jclass,
    jlong handle,
    jlong burstId) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring || burstId <= 0) return;
    entry->ring->discardDetachedBurst(static_cast<uint64_t>(burstId));
}

} // extern "C"

namespace {
std::string jstringToStd(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* utf = env->GetStringUTFChars(s, nullptr);
    if (!utf) return {};
    std::string out(utf);
    env->ReleaseStringUTFChars(s, utf);
    return out;
}

jobject buildVulkanResultObject(JNIEnv* env, const lumapro::NativeVulkanDevelopSummary& res) {
    jclass resCls = env->FindClass("com/lumapro/camera/camera/NativeRawPipeline$NativeVulkanResult");
    if (!resCls) return nullptr;
    jmethodID ctor = env->GetMethodID(
        resCls, "<init>", "(ZIIIJJZZZZZIIDDDJ[BLjava/lang/String;)V");
    if (!ctor) {
        env->DeleteLocalRef(resCls);
        return nullptr;
    }

    jbyteArray thumbArr = nullptr;
    if (!res.thumbRgba160.empty()) {
        thumbArr = env->NewByteArray(static_cast<jsize>(res.thumbRgba160.size()));
        if (thumbArr) {
            env->SetByteArrayRegion(
                thumbArr, 0, static_cast<jsize>(res.thumbRgba160.size()),
                reinterpret_cast<const jbyte*>(res.thumbRgba160.data()));
        }
    }
    jstring errStr = env->NewStringUTF(res.errorMsg.c_str());

    jobject obj = env->NewObject(
        resCls, ctor,
        res.ok ? JNI_TRUE : JNI_FALSE,
        static_cast<jint>(res.outWidth),
        static_cast<jint>(res.outHeight),
        static_cast<jint>(res.refIso),
        static_cast<jlong>(res.refExposureNs),
        static_cast<jlong>(res.refTimestampNs),
        res.hadHighlightBracket ? JNI_TRUE : JNI_FALSE,
        res.dngRaw16Written ? JNI_TRUE : JNI_FALSE,
        res.mergedDngWritten ? JNI_TRUE : JNI_FALSE,
        res.usedCustomLut ? JNI_TRUE : JNI_FALSE,
        res.wroteUltraHdr ? JNI_TRUE : JNI_FALSE,
        static_cast<jint>(res.keptFrames),
        static_cast<jint>(res.zeroCopyAhbFrames),
        static_cast<jdouble>(res.alignDurationMs),
        static_cast<jdouble>(res.vkDurationMs),
        static_cast<jdouble>(res.jpegDurationMs),
        static_cast<jlong>(res.jpegBytes),
        thumbArr,
        errStr);

    if (thumbArr) env->DeleteLocalRef(thumbArr);
    env->DeleteLocalRef(errStr);
    env->DeleteLocalRef(resCls);
    return obj;
}
} // namespace

extern "C" {

JNIEXPORT jobject JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeDevelopDetachedBurstVulkanToFd(
    JNIEnv* env,
    jclass,
    jlong handle,
    jlong burstId,
    jfloatArray blackLevel4Arr,
    jfloatArray awbGainsArr,
    jfloatArray ccmColMajorArr,
    jint lscCols,
    jint lscRows,
    jfloatArray lscRgbaArr,
    jfloat photoRawGain,
    jint sensorRotation,
    jboolean mirrorX,
    jfloat zoomRatio,
    jfloat upscaleFactor,
    jint presetId,
    jint skinGuard,
    jboolean applyCustomLut,
    jfloat lutIntensity,
    jboolean applyPresetLut,
    jfloatArray gradeFloatsArr,
    jobject outDngDirectBuf,
    jboolean mergedMultiFrameDng,
    jboolean ultraHdrEnabled,
    jfloat aperture,
    jfloat focalLengthMm,
    jstring exifSoftware,
    jstring exifDateTime,
    jint outFd) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring || burstId <= 0) return nullptr;

    float blk4[4] = {64.0f, 64.0f, 64.0f, 64.0f};
    if (blackLevel4Arr && env->GetArrayLength(blackLevel4Arr) >= 4) {
        env->GetFloatArrayRegion(blackLevel4Arr, 0, 4, blk4);
    }
    float awb[3] = {1.0f, 1.0f, 1.0f};
    if (awbGainsArr && env->GetArrayLength(awbGainsArr) >= 3) {
        env->GetFloatArrayRegion(awbGainsArr, 0, 3, awb);
    }
    float ccm[9] = {1,0,0, 0,1,0, 0,0,1};
    if (ccmColMajorArr && env->GetArrayLength(ccmColMajorArr) >= 9) {
        env->GetFloatArrayRegion(ccmColMajorArr, 0, 9, ccm);
    }
    std::vector<float> lscCopy;
    if (lscRgbaArr) {
        jsize n = env->GetArrayLength(lscRgbaArr);
        if (n > 0) {
            lscCopy.resize(static_cast<size_t>(n));
            env->GetFloatArrayRegion(lscRgbaArr, 0, n, lscCopy.data());
        }
    }

    lumapro::VkGradeParams gp;
    gp.presetId = presetId;
    gp.skinGuard = skinGuard;
    gp.applyCustomLut = (applyCustomLut == JNI_TRUE);
    gp.lutIntensity = lutIntensity;
    gp.applyPresetLut = (applyPresetLut == JNI_TRUE);
    if (gradeFloatsArr) {
        jsize gLen = env->GetArrayLength(gradeFloatsArr);
        if (gLen >= 13) {
            float gf[21] = {};
            jsize copyN = std::min<jsize>(gLen, 21);
            env->GetFloatArrayRegion(gradeFloatsArr, 0, copyN, gf);
            gp.presetIntensity       = gf[0];
            gp.denoise               = gf[1];
            gp.sharpness             = gf[2];
            gp.tone                  = gf[3];
            gp.warmth                = gf[4];
            gp.contrast              = gf[5];
            gp.saturation            = gf[6];
            gp.vibrance              = gf[7];
            gp.shadows               = gf[8];
            gp.highlights            = gf[9];
            gp.grain                 = gf[10];
            gp.vignette              = gf[11];
            gp.timeSeed              = gf[12];
            if (copyN >= 17) {
                gp.styleTone             = gf[13];
                gp.styleColor            = gf[14];
                gp.halation              = gf[15];
                gp.opticalSharpnessScale = gf[16];
            }
            if (copyN >= 18) {
                gp.skinSmoothFallback    = gf[17];
            }
            if (copyN >= 21) {
                gp.hdrLtmStrength        = gf[18];
                gp.evBiasGainMul         = gf[19];
                gp.defringeStrength      = gf[20];
            }
        }
    }

    uint8_t* dngDst = nullptr;
    size_t dngCap = 0;
    if (outDngDirectBuf != nullptr) {
        void* addr = env->GetDirectBufferAddress(outDngDirectBuf);
        jlong cap = env->GetDirectBufferCapacity(outDngDirectBuf);
        if (addr != nullptr && cap > 0) {
            dngDst = static_cast<uint8_t*>(addr);
            dngCap = static_cast<size_t>(cap);
        }
    }

    lumapro::JpegExifInfo exifInfo;
    exifInfo.aperture = aperture;
    exifInfo.focalLengthMm = focalLengthMm;
    std::string sw = jstringToStd(env, exifSoftware);
    std::string dt = jstringToStd(env, exifDateTime);
    if (!sw.empty()) exifInfo.software = std::move(sw);
    if (!dt.empty()) exifInfo.dateTime = std::move(dt);

    lumapro::NativeVulkanDevelopSummary res = entry->ring->developDetachedBurstVulkan(
        static_cast<uint64_t>(burstId),
        blk4, awb, ccm,
        lscCols, lscRows, lscCopy.empty() ? nullptr : lscCopy.data(),
        photoRawGain, sensorRotation, mirrorX == JNI_TRUE, zoomRatio, upscaleFactor, gp,
        dngDst, dngCap,
        mergedMultiFrameDng == JNI_TRUE,
        ultraHdrEnabled == JNI_TRUE,
        &exifInfo,
        outFd);

    return buildVulkanResultObject(env, res);
}

JNIEXPORT jobject JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeFinalizeAndDevelopVulkanToFd(
    JNIEnv* env,
    jclass,
    jlong handle,
    jfloatArray blackLevel4Arr,
    jfloatArray awbGainsArr,
    jfloatArray ccmColMajorArr,
    jint lscCols,
    jint lscRows,
    jfloatArray lscRgbaArr,
    jfloat photoRawGain,
    jint sensorRotation,
    jboolean mirrorX,
    jfloat zoomRatio,
    jfloat upscaleFactor,
    jint presetId,
    jint skinGuard,
    jboolean applyCustomLut,
    jfloat lutIntensity,
    jboolean applyPresetLut,
    jfloatArray gradeFloatsArr,
    jobject outDngDirectBuf,
    jboolean mergedMultiFrameDng,
    jboolean ultraHdrEnabled,
    jfloat aperture,
    jfloat focalLengthMm,
    jstring exifSoftware,
    jstring exifDateTime,
    jint outFd) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return nullptr;
    uint64_t burstId = entry->ring->detachActiveBurst();
    if (burstId == 0) return nullptr;
    return Java_com_lumapro_camera_camera_NativeRawPipeline_nativeDevelopDetachedBurstVulkanToFd(
        env, nullptr, handle, static_cast<jlong>(burstId),
        blackLevel4Arr, awbGainsArr, ccmColMajorArr, lscCols, lscRows, lscRgbaArr,
        photoRawGain, sensorRotation, mirrorX, zoomRatio, upscaleFactor,
        presetId, skinGuard, applyCustomLut, lutIntensity, applyPresetLut, gradeFloatsArr,
        outDngDirectBuf, mergedMultiFrameDng, ultraHdrEnabled, aperture, focalLengthMm,
        exifSoftware, exifDateTime, outFd);
}

JNIEXPORT void JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeDestroyRawRing(
    JNIEnv* env,
    jclass,
    jlong handle) {
    std::shared_ptr<RingHandleEntry> entry;
    {
        std::lock_guard<std::mutex> lock(gHandleMutex);
        auto it = gRingHandles.find(handle);
        if (it == gRingHandles.end()) return;
        entry = std::move(it->second);
        gRingHandles.erase(it);
    }
    if (entry) {
        if (entry->ring) {
            entry->ring->shutdown();
        }
        if (entry->callbackGlobalRef) {
            env->DeleteGlobalRef(entry->callbackGlobalRef);
            entry->callbackGlobalRef = nullptr;
            entry->onFrameMethod = nullptr;
        }
    }
}

} // extern "C"
