// Minimal JNI bridge between Kotlin's RnnoiseProcessor and vendored RNNoise.
//
// Kotlin works in normalized float samples [-1, 1]. RNNoise's public API works
// in the same numeric range as 16-bit PCM ([-32768, 32767]), so this wrapper
// scales on the way in/out. Every native frame is exactly 480 samples at
// 48 kHz (10 ms); callers must chunk audio before calling.
//
// The Kotlin side owns synchronization (AudioProcessorChain methods are
// synchronized), so the handle has no mutex of its own.

#include <jni.h>
#include <android/log.h>

#include <cmath>
#include <cstring>
#include <new>

#include "rnnoise.h"

namespace {

constexpr const char* kTag = "RideLinkRnnoise";
constexpr int kFrameSize = 480;
constexpr float kPcmScale = 32768.0f;
constexpr float kInvPcmScale = 1.0f / kPcmScale;

struct RnnoiseHandle {
    DenoiseState* state;
};

inline float sanitize(float x) {
    if (!std::isfinite(x)) return 0.0f;
    if (x > 1.0f) return 1.0f;
    if (x < -1.0f) return -1.0f;
    return x;
}

void logError(const char* message) {
    __android_log_print(ANDROID_LOG_ERROR, kTag, "%s", message);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_ridelink_intercom_audio_dsp_RnnoiseProcessor_nativeCreate(JNIEnv*, jobject) {
    if (rnnoise_get_frame_size() != kFrameSize) {
        logError("RNNoise frame size is not 480; refusing to create processor");
        return 0;
    }
    auto* handle = new (std::nothrow) RnnoiseHandle{nullptr};
    if (handle == nullptr) {
        logError("Out of memory allocating RNNoise handle");
        return 0;
    }
    handle->state = rnnoise_create(nullptr);
    if (handle->state == nullptr) {
        logError("rnnoise_create() failed (model init error)");
        delete handle;
        return 0;
    }
    return reinterpret_cast<jlong>(handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_ridelink_intercom_audio_dsp_RnnoiseProcessor_nativeDestroy(JNIEnv*, jobject, jlong ptr) {
    if (ptr == 0) return;
    auto* handle = reinterpret_cast<RnnoiseHandle*>(ptr);
    if (handle->state != nullptr) {
        rnnoise_destroy(handle->state);
        handle->state = nullptr;
    }
    delete handle;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ridelink_intercom_audio_dsp_RnnoiseProcessor_nativeReset(JNIEnv*, jobject, jlong ptr) {
    if (ptr == 0) return;
    auto* handle = reinterpret_cast<RnnoiseHandle*>(ptr);
    if (handle->state == nullptr) return;
    // rnnoise_init() zeroes the whole DenoiseState and rebinds the built-in
    // model tables, which is equivalent to a fresh rnnoise_create().
    if (rnnoise_init(handle->state, nullptr) != 0) {
        logError("rnnoise_init() failed during reset");
    }
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_ridelink_intercom_audio_dsp_RnnoiseProcessor_nativeProcess(
    JNIEnv* env,
    jobject,
    jlong ptr,
    jfloatArray inArray,
    jfloatArray outArray) {
    if (ptr == 0 || inArray == nullptr || outArray == nullptr) return 0.0f;
    auto* handle = reinterpret_cast<RnnoiseHandle*>(ptr);
    if (handle->state == nullptr) return 0.0f;

    const jsize inLen = env->GetArrayLength(inArray);
    const jsize outLen = env->GetArrayLength(outArray);
    if (inLen < kFrameSize || outLen < kFrameSize) {
        logError("processFrame() requires 480-sample float buffers");
        return 0.0f;
    }

    float input[kFrameSize];
    float output[kFrameSize];
    env->GetFloatArrayRegion(inArray, 0, kFrameSize, input);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return 0.0f;
    }

    for (int i = 0; i < kFrameSize; ++i) {
        input[i] = sanitize(input[i]) * kPcmScale;
    }

    const float vad = rnnoise_process_frame(handle->state, output, input);

    for (int i = 0; i < kFrameSize; ++i) {
        output[i] = sanitize(output[i] * kInvPcmScale);
    }
    env->SetFloatArrayRegion(outArray, 0, kFrameSize, output);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return 0.0f;
    }

    if (!std::isfinite(vad)) return 0.0f;
    if (vad < 0.0f) return 0.0f;
    if (vad > 1.0f) return 1.0f;
    return static_cast<jfloat>(vad);
}
