#include <jni.h>
#include <cstdint>
#include <memory>
#include <mutex>
#include <vector>

#include "aaudio_exclusive_engine.h"
#include "audio_types.h"
#include "dsd_packer.h"
#include "usb_direct_engine.h"

namespace {

JavaVM* gJavaVm = nullptr;

class JniCallbackRef {
public:
    JniCallbackRef() = default;
    ~JniCallbackRef() { clear(); }

    void set(JNIEnv* env, jobject obj, const char* methodName) {
        jobject newGlobal = nullptr;
        jmethodID newMethod = nullptr;
        if (env && obj) {
            newGlobal = env->NewGlobalRef(obj);
            jclass cls = env->GetObjectClass(obj);
            if (cls) {
                newMethod = env->GetMethodID(cls, methodName, "(I)V");
                env->DeleteLocalRef(cls);
            }
            if (!newMethod && newGlobal) {
                env->DeleteGlobalRef(newGlobal);
                newGlobal = nullptr;
            }
        }
        jobject oldGlobal = nullptr;
        {
            std::lock_guard<std::mutex> lock(mu_);
            oldGlobal = globalObj_;
            globalObj_ = newGlobal;
            methodId_ = newMethod;
        }
        if (oldGlobal && env) {
            env->DeleteGlobalRef(oldGlobal);
        } else if (oldGlobal) {
            deleteGlobalRefDetached(oldGlobal);
        }
    }

    void clear() {
        jobject oldGlobal = nullptr;
        {
            std::lock_guard<std::mutex> lock(mu_);
            oldGlobal = globalObj_;
            globalObj_ = nullptr;
            methodId_ = nullptr;
        }
        if (oldGlobal) {
            deleteGlobalRefDetached(oldGlobal);
        }
    }

    void invoke(int32_t code) {
        if (!gJavaVm) return;
        JNIEnv* env = nullptr;
        bool attached = false;
        if (gJavaVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (gJavaVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
            attached = true;
        }
        jobject localObj = nullptr;
        jmethodID mid = nullptr;
        {
            std::lock_guard<std::mutex> lock(mu_);
            if (globalObj_ && methodId_) {
                localObj = env->NewLocalRef(globalObj_);
                mid = methodId_;
            }
        }
        if (localObj && mid) {
            env->CallVoidMethod(localObj, mid, static_cast<jint>(code));
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->DeleteLocalRef(localObj);
        }
        if (attached) gJavaVm->DetachCurrentThread();
    }

private:
    static void deleteGlobalRefDetached(jobject ref) {
        if (!ref || !gJavaVm) return;
        JNIEnv* env = nullptr;
        bool attached = false;
        if (gJavaVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (gJavaVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
            attached = true;
        }
        env->DeleteGlobalRef(ref);
        if (attached) gJavaVm->DetachCurrentThread();
    }

    std::mutex mu_;
    jobject globalObj_ = nullptr;
    jmethodID methodId_ = nullptr;
};

struct AAudioHolder {
    usb_exclusive::AAudioExclusiveEngine engine;
    std::shared_ptr<JniCallbackRef> cb = std::make_shared<JniCallbackRef>();
};

struct UsbDirectHolder {
    usb_exclusive::UsbDirectEngine engine;
    std::shared_ptr<JniCallbackRef> cb = std::make_shared<JniCallbackRef>();
};

jintArray makeIntArray(JNIEnv* env, const int32_t* values, jsize count) {
    jintArray arr = env->NewIntArray(count);
    if (arr) {
        env->SetIntArrayRegion(arr, 0, count, values);
    }
    return arr;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    gJavaVm = vm;
    return JNI_VERSION_1_6;
}

// ==================== AAudio JNI ====================

extern "C" JNIEXPORT jlong JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioCreate(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new AAudioHolder());
}

extern "C" JNIEXPORT void JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioDestroy(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<AAudioHolder*>(handle);
    if (!holder) return;
    holder->engine.setDisconnectCallback(nullptr);
    holder->engine.close();
    holder->cb->clear();
    delete holder;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioOpen(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint deviceId,
    jint sampleRate,
    jint channelCount,
    jint formatCode,
    jboolean requireExclusive
) {
    auto* holder = reinterpret_cast<AAudioHolder*>(handle);
    if (!holder) {
        int32_t err[9] = {-1};
        return makeIntArray(env, err, 9);
    }
    auto res = holder->engine.open(
        deviceId, sampleRate, channelCount, formatCode, requireExclusive == JNI_TRUE
    );
    int32_t out[9] = {
        res.status,
        res.actualSampleRate,
        res.actualChannelCount,
        res.actualFormatCode,
        res.actualSharingMode,
        res.actualPerformanceMode,
        res.actualDeviceId,
        res.framesPerBurst,
        res.bufferCapacityInFrames
    };
    return makeIntArray(env, out, 9);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioStart(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<AAudioHolder*>(handle);
    return holder ? holder->engine.start() : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioPause(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<AAudioHolder*>(handle);
    return holder ? holder->engine.pause() : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioFlush(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<AAudioHolder*>(handle);
    return holder ? holder->engine.flush() : -1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioClose(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<AAudioHolder*>(handle);
    if (holder) holder->engine.close();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioWrite(
    JNIEnv* env,
    jobject,
    jlong handle,
    jbyteArray data,
    jint offset,
    jint length
) {
    auto* holder = reinterpret_cast<AAudioHolder*>(handle);
    if (!holder || !data || offset < 0 || length <= 0) return -1;
    const jsize arrLen = env->GetArrayLength(data);
    if (offset > arrLen || length > arrLen - offset) return -1;
    jbyte* ptr = env->GetByteArrayElements(data, nullptr);
    if (!ptr) return -1;
    const int32_t written = holder->engine.writeBytes(
        reinterpret_cast<const uint8_t*>(ptr + offset), length
    );
    env->ReleaseByteArrayElements(data, ptr, JNI_ABORT);
    return written;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioIsDisconnected(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<AAudioHolder*>(handle);
    return (holder && holder->engine.isDisconnected()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeAAudioSetCallback(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject callback
) {
    auto* holder = reinterpret_cast<AAudioHolder*>(handle);
    if (!holder) return;
    if (!callback) {
        holder->engine.setDisconnectCallback(nullptr);
        holder->cb->clear();
        return;
    }
    holder->cb->set(env, callback, "onDisconnected");
    auto cbRef = holder->cb;
    holder->engine.setDisconnectCallback([cbRef](int32_t err) {
        cbRef->invoke(err);
    });
}

// ==================== USB Direct JNI ====================

extern "C" JNIEXPORT jlong JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectCreate(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new UsbDirectHolder());
}

extern "C" JNIEXPORT void JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectDestroy(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    if (!holder) return;
    holder->engine.setDisconnectCallback(nullptr);
    holder->engine.close();
    holder->cb->clear();
    delete holder;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectProbe(
    JNIEnv* env,
    jobject,
    jlong handle,
    jbyteArray rawDescriptors
) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    if (!holder || !rawDescriptors) {
        int32_t err[10] = {-1};
        return makeIntArray(env, err, 10);
    }
    const jsize len = env->GetArrayLength(rawDescriptors);
    jbyte* ptr = env->GetByteArrayElements(rawDescriptors, nullptr);
    if (!ptr) {
        int32_t err[10] = {-1};
        return makeIntArray(env, err, 10);
    }
    auto res = holder->engine.probeDescriptors(reinterpret_cast<const uint8_t*>(ptr), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(rawDescriptors, ptr, JNI_ABORT);

    int32_t out[10] = {
        res.status,
        res.uacVersion,
        res.numAltSettings,
        res.clockSourceId,
        res.featureUnitId,
        res.hasHwVolume ? 1 : 0,
        res.hasHwMute ? 1 : 0,
        res.minDbX256,
        res.maxDbX256,
        res.resDbX256
    };
    return makeIntArray(env, out, 10);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectOpen(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint usbFd,
    jbyteArray rawDescriptors,
    jint sampleRate,
    jint bitDepth,
    jint channelCount,
    jboolean isDsd,
    jboolean preferNativeDsd,
    jboolean dsdLsbFirst
) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    if (!holder || !rawDescriptors) {
        int32_t err[14] = {-1};
        return makeIntArray(env, err, 14);
    }
    const jsize len = env->GetArrayLength(rawDescriptors);
    jbyte* ptr = env->GetByteArrayElements(rawDescriptors, nullptr);
    if (!ptr) {
        int32_t err[14] = {-1};
        return makeIntArray(env, err, 14);
    }
    auto res = holder->engine.open(
        usbFd,
        reinterpret_cast<const uint8_t*>(ptr),
        static_cast<size_t>(len),
        sampleRate,
        bitDepth,
        channelCount,
        isDsd == JNI_TRUE,
        preferNativeDsd == JNI_TRUE,
        dsdLsbFirst == JNI_TRUE
    );
    env->ReleaseByteArrayElements(rawDescriptors, ptr, JNI_ABORT);

    int32_t out[14] = {
        res.status,
        res.actualSampleRate,
        res.actualBitDepth,
        res.actualDsdMode,
        res.hasHwVolume ? 1 : 0,
        res.hasHwMute ? 1 : 0,
        res.minDbX256,
        res.maxDbX256,
        res.resDbX256,
        res.curDbX256,
        res.altSetting,
        res.epOut,
        res.epFeedback,
        res.uacVersion
    };
    return makeIntArray(env, out, 14);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectStart(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    return holder ? holder->engine.start() : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectPause(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    return holder ? holder->engine.pause() : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectFlush(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    return holder ? holder->engine.flush() : -1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectClose(JNIEnv*, jobject, jlong handle) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    if (holder) holder->engine.close();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectWrite(
    JNIEnv* env,
    jobject,
    jlong handle,
    jbyteArray data,
    jint offset,
    jint length
) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    if (!holder || !data || offset < 0 || length <= 0) return -1;
    const jsize arrLen = env->GetArrayLength(data);
    if (offset > arrLen || length > arrLen - offset) return -1;
    jbyte* ptr = env->GetByteArrayElements(data, nullptr);
    if (!ptr) return -1;
    const int32_t written = holder->engine.writeBytes(
        reinterpret_cast<const uint8_t*>(ptr + offset), length
    );
    env->ReleaseByteArrayElements(data, ptr, JNI_ABORT);
    return written;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectSetHardwareVolume(
    JNIEnv*, jobject, jlong handle, jint dbX256
) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    return holder ? holder->engine.setHardwareVolumeDbX256(dbX256) : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectSetHardwareMute(
    JNIEnv*, jobject, jlong handle, jboolean muted
) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    return holder ? holder->engine.setHardwareMute(muted == JNI_TRUE) : -1;
}

/**
 * USBDAC 风格实时位完美审计：把 native 总线侧锁存/计数交给 Kotlin 侧
 * BitPerfectVerdict.fromNative() 合并格式与软件增益标志后给出 Verified / 主因。
 * 布局与 BitPerfectVerdict.fromNative 的契约一致（14 个 int）。
 */
extern "C" JNIEXPORT jintArray JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectGetVerdict(
    JNIEnv* env, jobject, jlong handle
) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    int32_t out[14] = {0};
    if (holder) {
        const auto v = holder->engine.verdict();
        out[0] = v.streamRunning ? 1 : 0;
        out[1] = v.clockVerified ? 1 : 0;
        out[2] = v.payloadAudited ? 1 : 0;
        out[3] = v.lostFramesLatched ? 1 : 0;
        out[4] = v.feedbackLocked ? 1 : 0;
        out[5] = v.feedbackEndpointPresent ? 1 : 0;
        out[6] = v.asyncNeedsFeedback ? 1 : 0;
        out[7] = static_cast<int32_t>(v.lostFrameCount);
        out[8] = static_cast<int32_t>(v.underrunCount);
        out[9] = static_cast<int32_t>(v.transferErrors);
        out[10] = static_cast<int32_t>(v.payloadBytes);
        out[11] = v.startupVolumeApplied ? 1 : 0;
        out[12] = v.originalVolumeDbX256;
        out[13] = v.currentVolumeDbX256;
    }
    return makeIntArray(env, out, 14);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectGetLastError(
    JNIEnv* env, jobject, jlong handle
) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    if (!holder) return env->NewStringUTF("invalid handle");
    return env->NewStringUTF(holder->engine.lastError().c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectIsDisconnected(
    JNIEnv*, jobject, jlong handle
) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    return (holder && holder->engine.isDisconnected()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativeUsbDirectSetCallback(
    JNIEnv* env, jobject, jlong handle, jobject callback
) {
    auto* holder = reinterpret_cast<UsbDirectHolder*>(handle);
    if (!holder) return;
    if (!callback) {
        holder->engine.setDisconnectCallback(nullptr);
        holder->cb->clear();
        return;
    }
    holder->cb->set(env, callback, "onDisconnected");
    auto cbRef = holder->cb;
    holder->engine.setDisconnectCallback([cbRef](int32_t reason) {
        cbRef->invoke(reason);
    });
}

// ==================== DSD Packer JNI ====================

extern "C" JNIEXPORT jintArray JNICALL
Java_com_musicplayer_usbexclusive_backend_NativeBridges_nativePackDoP32(
    JNIEnv* env,
    jobject,
    jbyteArray src,
    jint srcOff,
    jint srcBytes,
    jint channels,
    jboolean lsbFirst,
    jint markerToggleState,
    jbyteArray dst,
    jint dstOff
) {
    if (!src || !dst || srcOff < 0 || dstOff < 0 || srcBytes <= 0 || channels <= 0) {
        int32_t err[2] = {0, markerToggleState};
        return makeIntArray(env, err, 2);
    }
    const jsize srcLen = env->GetArrayLength(src);
    const jsize dstLen = env->GetArrayLength(dst);
    if (srcOff > srcLen || srcBytes > srcLen - srcOff || dstOff > dstLen) {
        int32_t err[2] = {0, markerToggleState};
        return makeIntArray(env, err, 2);
    }
    const size_t groupIn = static_cast<size_t>(channels) * 2u;
    const size_t neededDst = (static_cast<size_t>(srcBytes) / groupIn) * static_cast<size_t>(channels) * 4u;
    if (neededDst > static_cast<size_t>(dstLen - dstOff)) {
        int32_t err[2] = {0, markerToggleState};
        return makeIntArray(env, err, 2);
    }
    jbyte* sPtr = env->GetByteArrayElements(src, nullptr);
    jbyte* dPtr = env->GetByteArrayElements(dst, nullptr);
    if (!sPtr || !dPtr) {
        if (sPtr) env->ReleaseByteArrayElements(src, sPtr, JNI_ABORT);
        if (dPtr) env->ReleaseByteArrayElements(dst, dPtr, JNI_ABORT);
        int32_t err[2] = {0, markerToggleState};
        return makeIntArray(env, err, 2);
    }
    usb_exclusive::DsdPacker packer;
    packer.setMarkerToggle(markerToggleState);
    const size_t written = packer.packDoP32(
        reinterpret_cast<const uint8_t*>(sPtr + srcOff),
        static_cast<size_t>(srcBytes),
        static_cast<uint32_t>(channels),
        lsbFirst == JNI_TRUE,
        reinterpret_cast<uint8_t*>(dPtr + dstOff)
    );
    env->ReleaseByteArrayElements(src, sPtr, JNI_ABORT);
    env->ReleaseByteArrayElements(dst, dPtr, 0);
    int32_t out[2] = {static_cast<int32_t>(written), packer.markerToggle()};
    return makeIntArray(env, out, 2);
}
