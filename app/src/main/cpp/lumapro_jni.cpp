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

constexpr const char* kJniTag = "LumaProJNI";

JavaVM* gJavaVm = nullptr;

struct RingHandleEntry {
    std::shared_ptr<lumapro::NativeRawRing> ring;
    jobject callbackGlobalRef = nullptr;
    jmethodID onFrameMethod = nullptr;
};

std::mutex gHandleMutex;
jlong gNextHandleId = 1;
std::unordered_map<jlong, std::shared_ptr<RingHandleEntry>> gRingHandles;
std::unordered_map<uint64_t, std::shared_ptr<lumapro::NativeRawRing>> gInFlightBurstRings;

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

JNIEXPORT jboolean JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeStartBurst(
    JNIEnv*,
    jclass,
    jlong handle,
    jint targetCount,
    jboolean usesShasta,
    jint cfaPattern,
    jfloat blackLevel,
    jfloat whiteLevel,
    jboolean hdrPlusEnhanced,
    jint fallbackIso,
    jlong fallbackExpNs) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return JNI_FALSE;
    bool ok = entry->ring->startBurst(
        targetCount,
        usesShasta == JNI_TRUE,
        cfaPattern,
        blackLevel,
        whiteLevel,
        hdrPlusEnhanced == JNI_TRUE,
        fallbackIso,
        fallbackExpNs);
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

JNIEXPORT jobject JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeFinalizeSabreBurst(
    JNIEnv* env,
    jclass,
    jlong handle,
    jint lscCols,
    jint lscRows,
    jfloatArray lscRgbaArray) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return nullptr;

    std::vector<float> lscCopy;
    if (lscRgbaArray != nullptr) {
        jsize n = env->GetArrayLength(lscRgbaArray);
        if (n > 0) {
            lscCopy.resize(static_cast<size_t>(n));
            env->GetFloatArrayRegion(lscRgbaArray, 0, n, lscCopy.data());
        }
    }

    lumapro::FinalizedNativeBurst burst;
    bool ok = entry->ring->finalizeSabreBurst(
        lscCols,
        lscRows,
        lscCopy.empty() ? nullptr : lscCopy.data(),
        burst);
    if (!ok || burst.frames.empty()) return nullptr;

    jclass frameCls = env->FindClass("com/lumapro/camera/camera/NativeRawPipeline$NativeAlignedFrame");
    jclass burstCls = env->FindClass("com/lumapro/camera/camera/NativeRawPipeline$NativeAlignedBurst");
    if (!frameCls || !burstCls) {
        __android_log_print(ANDROID_LOG_ERROR, kJniTag, "Failed to find Kotlin JNI bridge classes");
        entry->ring->releaseBurst(burst.burstId);
        return nullptr;
    }

    jmethodID frameCtor = env->GetMethodID(
        frameCls, "<init>", "(Ljava/nio/ByteBuffer;I[FFZZIIZ)V");
    jmethodID burstCtor = env->GetMethodID(
        burstCls, "<init>",
        "(JIIIJZFFFIIIDLjava/lang/String;[Lcom/lumapro/camera/camera/NativeRawPipeline$NativeAlignedFrame;)V");
    if (!frameCtor || !burstCtor) {
        __android_log_print(ANDROID_LOG_ERROR, kJniTag, "Failed to find Kotlin JNI bridge constructors");
        entry->ring->releaseBurst(burst.burstId);
        return nullptr;
    }

    jobjectArray frameArray = env->NewObjectArray(
        static_cast<jsize>(burst.frames.size()), frameCls, nullptr);
    if (!frameArray) {
        entry->ring->releaseBurst(burst.burstId);
        return nullptr;
    }

    for (size_t i = 0; i < burst.frames.size(); ++i) {
        const auto& fv = burst.frames[i];
        jobject directBuf = env->NewDirectByteBuffer(fv.dataPtr, static_cast<jlong>(fv.dataBytes));
        jfloatArray flowArr = env->NewFloatArray(lumapro::kAlignTileCount * 2);
        if (!directBuf || !flowArr) {
            entry->ring->releaseBurst(burst.burstId);
            return nullptr;
        }
        env->SetFloatArrayRegion(flowArr, 0, lumapro::kAlignTileCount * 2, fv.flowGrid);

        jobject frameObj = env->NewObject(
            frameCls,
            frameCtor,
            directBuf,
            static_cast<jint>(fv.rowStridePixels),
            flowArr,
            static_cast<jfloat>(fv.gainMatch),
            fv.isReference ? JNI_TRUE : JNI_FALSE,
            fv.isShastaDark ? JNI_TRUE : JNI_FALSE,
            static_cast<jint>(fv.ahbFormat),
            static_cast<jint>(fv.ahbUsage & 0xFFFFFFFFULL),
            fv.mappedViaAhbLock ? JNI_TRUE : JNI_FALSE);

        env->SetObjectArrayElement(frameArray, static_cast<jsize>(i), frameObj);
        env->DeleteLocalRef(frameObj);
        env->DeleteLocalRef(flowArr);
        env->DeleteLocalRef(directBuf);
    }

    jstring modeStr = env->NewStringUTF(burst.mappingMode.c_str());
    jobject burstObj = env->NewObject(
        burstCls,
        burstCtor,
        static_cast<jlong>(burst.burstId),
        static_cast<jint>(burst.width),
        static_cast<jint>(burst.height),
        static_cast<jint>(burst.refIso),
        static_cast<jlong>(burst.refExposureNs),
        burst.hadHighlightBracket ? JNI_TRUE : JNI_FALSE,
        static_cast<jfloat>(burst.aeStats.autoExposureGain),
        static_cast<jfloat>(burst.aeStats.maxHighlightGain),
        static_cast<jfloat>(burst.aeStats.blackFloor),
        static_cast<jint>(burst.totalReceived),
        static_cast<jint>(burst.keptCount),
        static_cast<jint>(burst.evictedCount),
        static_cast<jdouble>(burst.alignDurationMs),
        modeStr,
        frameArray);

    env->DeleteLocalRef(modeStr);
    env->DeleteLocalRef(frameArray);
    env->DeleteLocalRef(frameCls);
    env->DeleteLocalRef(burstCls);

    if (!burstObj) {
        entry->ring->releaseBurst(burst.burstId);
        return nullptr;
    }

    {
        std::lock_guard<std::mutex> lock(gHandleMutex);
        gInFlightBurstRings.emplace(burst.burstId, entry->ring);
    }
    return burstObj;
}

JNIEXPORT void JNICALL
Java_com_lumapro_camera_camera_NativeRawPipeline_nativeReleaseBurst(
    JNIEnv*,
    jclass,
    jlong handle,
    jlong burstId) {
    std::shared_ptr<lumapro::NativeRawRing> ring;
    {
        std::lock_guard<std::mutex> lock(gHandleMutex);
        auto it = gInFlightBurstRings.find(static_cast<uint64_t>(burstId));
        if (it != gInFlightBurstRings.end()) {
            ring = std::move(it->second);
            gInFlightBurstRings.erase(it);
        } else {
            auto hit = gRingHandles.find(handle);
            if (hit != gRingHandles.end() && hit->second) {
                ring = hit->second->ring;
            }
        }
    }
    if (ring) {
        ring->releaseBurst(static_cast<uint64_t>(burstId));
    }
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
    jfloatArray gradeFloatsArr,
    jint outFd) {
    auto entry = lookupHandle(handle);
    if (!entry || !entry->ring) return nullptr;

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
    if (gradeFloatsArr && env->GetArrayLength(gradeFloatsArr) >= 13) {
        float gf[13] = {};
        env->GetFloatArrayRegion(gradeFloatsArr, 0, 13, gf);
        gp.presetIntensity = gf[0];
        gp.denoise         = gf[1];
        gp.sharpness       = gf[2];
        gp.tone            = gf[3];
        gp.warmth          = gf[4];
        gp.contrast        = gf[5];
        gp.saturation      = gf[6];
        gp.vibrance        = gf[7];
        gp.shadows         = gf[8];
        gp.highlights      = gf[9];
        gp.grain           = gf[10];
        gp.vignette        = gf[11];
        gp.timeSeed        = gf[12];
    }

    lumapro::NativeVulkanDevelopSummary res = entry->ring->finalizeAndDevelopVulkan(
        blk4, awb, ccm,
        lscCols, lscRows, lscCopy.empty() ? nullptr : lscCopy.data(),
        photoRawGain, sensorRotation, mirrorX == JNI_TRUE, zoomRatio, upscaleFactor, gp, outFd);

    jclass resCls = env->FindClass("com/lumapro/camera/camera/NativeRawPipeline$NativeVulkanResult");
    if (!resCls) return nullptr;
    jmethodID ctor = env->GetMethodID(
        resCls, "<init>", "(ZIIIJZIIDDDJ[BLjava/lang/String;)V");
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
        res.hadHighlightBracket ? JNI_TRUE : JNI_FALSE,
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
