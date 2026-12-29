#include <jni.h>
#include <android/log.h>

#include <cstring>
#include <vector>

#include "hdr_plus_engine.h"
#include "long_exposure_stacker.h"
#include "yuv_compute_engine.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "HelioRawNative", __VA_ARGS__)

using namespace helioraw;

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeCreateLongExpStacker(
    JNIEnv*, jobject, jint width, jint height, jint mode, jfloat whiteLevel
) {
    auto* stacker = new LongExposureStacker(
        width, height,
        mode == 1 ? StackMode::LIGHTEN : StackMode::MEAN,
        whiteLevel
    );
    return reinterpret_cast<jlong>(stacker);
}

JNIEXPORT void JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeDestroyLongExpStacker(
    JNIEnv*, jobject, jlong handle
) {
    delete reinterpret_cast<LongExposureStacker*>(handle);
}

JNIEXPORT void JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeSetDarkFrame(
    JNIEnv* env, jobject, jlong handle, jobject buffer, jint rowStrideBytes, jfloatArray blackLevelArr
) {
    auto* stacker = reinterpret_cast<LongExposureStacker*>(handle);
    if (!stacker || !buffer || !blackLevelArr) return;
    auto* ptr = reinterpret_cast<const uint16_t*>(env->GetDirectBufferAddress(buffer));
    if (!ptr) return;
    float bl[4] = {0, 0, 0, 0};
    env->GetFloatArrayRegion(blackLevelArr, 0, 4, bl);
    stacker->setDarkFrame(ptr, rowStrideBytes / 2, bl);
}

JNIEXPORT jint JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeAccumulateLongExpFrame(
    JNIEnv* env, jobject, jlong handle, jobject buffer, jint rowStrideBytes, jfloatArray blackLevelArr
) {
    auto* stacker = reinterpret_cast<LongExposureStacker*>(handle);
    if (!stacker || !buffer) return 0;
    auto* ptr = reinterpret_cast<const uint16_t*>(env->GetDirectBufferAddress(buffer));
    if (!ptr) return stacker->frameCount();
    float bl[4] = {0, 0, 0, 0};
    env->GetFloatArrayRegion(blackLevelArr, 0, 4, bl);
    stacker->accumulateFrame(ptr, rowStrideBytes / 2, bl);
    return stacker->frameCount();
}

JNIEXPORT void JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeFinalizeLongExp(
    JNIEnv* env, jobject,
    jlong handle, jobject outDirectBuffer, jfloatArray blackLevelArr, jboolean suppressHotPixels
) {
    auto* stacker = reinterpret_cast<LongExposureStacker*>(handle);
    if (!stacker || !outDirectBuffer) return;
    auto* outPtr = reinterpret_cast<uint16_t*>(env->GetDirectBufferAddress(outDirectBuffer));
    if (!outPtr) return;
    float bl[4] = {0, 0, 0, 0};
    env->GetFloatArrayRegion(blackLevelArr, 0, 4, bl);
    stacker->finalize(outPtr, bl, suppressHotPixels == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeBuildLongExpPreview(
    JNIEnv* env, jobject,
    jlong handle, jobject rgbaOutBuffer, jint previewW, jint previewH, jfloatArray blackLevelArr
) {
    auto* stacker = reinterpret_cast<LongExposureStacker*>(handle);
    if (!stacker || !rgbaOutBuffer) return;
    auto* outPtr = reinterpret_cast<uint8_t*>(env->GetDirectBufferAddress(rgbaOutBuffer));
    if (!outPtr) return;
    float bl[4] = {0, 0, 0, 0};
    env->GetFloatArrayRegion(blackLevelArr, 0, 4, bl);
    stacker->buildPreview(outPtr, previewW, previewH, bl);
}

JNIEXPORT jintArray JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeMergeHdrPlus(
    JNIEnv* env, jobject,
    jobjectArray frameBuffers,
    jintArray rowStridesBytes,
    jint width, jint height,
    jint cfaPattern,
    jfloatArray blackLevelArr,
    jfloat whiteLevel,
    jfloatArray wbGainsArr,
    jfloatArray ccmArr,
    jfloat iso,
    jlong exposureNs,
    jobject outRawBuffer,
    jobject outRgbBuffer,
    jfloat shadowLift,
    jfloat highlightCompress,
    jfloat chromaNoiseScale
) {
    const int n = env->GetArrayLength(frameBuffers);
    std::vector<const uint16_t*> ptrs(n);
    std::vector<int> stridesPx(n);
    jint* stridesRaw = env->GetIntArrayElements(rowStridesBytes, nullptr);

    for (int i = 0; i < n; ++i) {
        jobject buf = env->GetObjectArrayElement(frameBuffers, i);
        ptrs[i] = reinterpret_cast<const uint16_t*>(env->GetDirectBufferAddress(buf));
        stridesPx[i] = stridesRaw[i] / 2;
        env->DeleteLocalRef(buf);
    }
    env->ReleaseIntArrayElements(rowStridesBytes, stridesRaw, JNI_ABORT);

    FrameMeta meta{};
    meta.width = width;
    meta.height = height;
    meta.cfaPattern = cfaPattern;
    meta.whiteLevel = whiteLevel;
    meta.iso = iso;
    meta.exposureNs = exposureNs;
    env->GetFloatArrayRegion(blackLevelArr, 0, 4, meta.blackLevel);
    env->GetFloatArrayRegion(wbGainsArr, 0, 4, meta.wbGains);
    env->GetFloatArrayRegion(ccmArr, 0, 9, meta.ccm);

    HdrMergeResult res = mergeHdrPlusBurst(
        ptrs, stridesPx, meta, outRgbBuffer != nullptr, shadowLift, highlightCompress
    );

    if (outRawBuffer && !res.mergedRaw.empty()) {
        std::memcpy(env->GetDirectBufferAddress(outRawBuffer),
                    res.mergedRaw.data(), res.mergedRaw.size() * sizeof(uint16_t));
    }
    if (outRgbBuffer && !res.developedRgb.empty()) {
        std::memcpy(env->GetDirectBufferAddress(outRgbBuffer),
                    res.developedRgb.data(), res.developedRgb.size());
    }

    LOGI("HDR+ RAW merged %d frames (ref=%d, meanDisp=%.2f px)",
         res.framesUsed, res.referenceIndex, res.meanDisplacementPx);

    jint stats[3] = {
        res.referenceIndex,
        res.framesUsed,
        static_cast<jint>(res.meanDisplacementPx * 100.0f)
    };
    jintArray ret = env->NewIntArray(3);
    env->SetIntArrayRegion(ret, 0, 3, stats);
    return ret;
}

// --- YUV_420_888 Computational Fallback (Full-res Selfie / Non-RAW sensors) ---

JNIEXPORT void JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeConvertYuvToRgb(
    JNIEnv* env, jobject,
    jobject yBuffer, jobject uBuffer, jobject vBuffer,
    jint width, jint height,
    jobject outRgbBuffer
) {
    if (!yBuffer || !uBuffer || !vBuffer || !outRgbBuffer) return;
    YuvFrameView view{
        reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuffer)),
        reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuffer)),
        reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuffer))
    };
    auto* outPtr = reinterpret_cast<uint8_t*>(env->GetDirectBufferAddress(outRgbBuffer));
    if (!view.y || !view.u || !view.v || !outPtr) return;
    convertYuv420ToSrgb(view, width, height, outPtr);
}

JNIEXPORT jintArray JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeMergeHdrPlusYuv(
    JNIEnv* env, jobject,
    jobjectArray yBuffers, jobjectArray uBuffers, jobjectArray vBuffers,
    jint width, jint height,
    jfloat iso,
    jobject outRgbBuffer,
    jfloat shadowLift,
    jfloat highlightCompress,
    jfloat chromaNoiseScale
) {
    const int n = env->GetArrayLength(yBuffers);
    std::vector<YuvFrameView> views;
    views.reserve(n);
    for (int i = 0; i < n; ++i) {
        jobject yb = env->GetObjectArrayElement(yBuffers, i);
        jobject ub = env->GetObjectArrayElement(uBuffers, i);
        jobject vb = env->GetObjectArrayElement(vBuffers, i);
        auto* yp = reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(yb));
        auto* up = reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(ub));
        auto* vp = reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(vb));
        if (yp && up && vp) views.push_back({yp, up, vp});
        env->DeleteLocalRef(yb);
        env->DeleteLocalRef(ub);
        env->DeleteLocalRef(vb);
    }

    YuvHdrResult res = mergeHdrPlusYuvBurst(views, width, height, iso, shadowLift, highlightCompress, chromaNoiseScale);
    if (outRgbBuffer && !res.rgb.empty()) {
        auto* outPtr = reinterpret_cast<uint8_t*>(env->GetDirectBufferAddress(outRgbBuffer));
        if (outPtr) std::memcpy(outPtr, res.rgb.data(), res.rgb.size());
    }

    LOGI("HDR+ YUV merged %d frames (ref=%d, meanDisp=%.2f px)",
         res.framesUsed, res.referenceIndex, res.meanDisplacementPx);

    jint stats[3] = {
        res.referenceIndex,
        res.framesUsed,
        static_cast<jint>(res.meanDisplacementPx * 100.0f)
    };
    jintArray ret = env->NewIntArray(3);
    env->SetIntArrayRegion(ret, 0, 3, stats);
    return ret;
}

JNIEXPORT jlong JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeCreateLongExpYuvStacker(
    JNIEnv*, jobject, jint width, jint height, jint mode
) {
    return reinterpret_cast<jlong>(new LongExposureYuvStacker(width, height, mode));
}

JNIEXPORT void JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeDestroyLongExpYuvStacker(
    JNIEnv*, jobject, jlong handle
) {
    delete reinterpret_cast<LongExposureYuvStacker*>(handle);
}

JNIEXPORT jint JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeAccumulateLongExpYuvFrame(
    JNIEnv* env, jobject, jlong handle, jobject yBuffer, jobject uBuffer, jobject vBuffer
) {
    auto* stacker = reinterpret_cast<LongExposureYuvStacker*>(handle);
    if (!stacker || !yBuffer || !uBuffer || !vBuffer) return 0;
    YuvFrameView view{
        reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuffer)),
        reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuffer)),
        reinterpret_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuffer))
    };
    if (!view.y || !view.u || !view.v) return stacker->frameCount();
    stacker->accumulateFrame(view);
    return stacker->frameCount();
}

JNIEXPORT void JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeFinalizeLongExpYuv(
    JNIEnv* env, jobject, jlong handle, jobject outRgbBuffer, jboolean suppressHotPixels
) {
    auto* stacker = reinterpret_cast<LongExposureYuvStacker*>(handle);
    if (!stacker || !outRgbBuffer) return;
    auto* outPtr = reinterpret_cast<uint8_t*>(env->GetDirectBufferAddress(outRgbBuffer));
    if (!outPtr) return;
    stacker->finalize(outPtr, suppressHotPixels == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_helioraw_camera_imaging_NativeProcessor_nativeBuildLongExpYuvPreview(
    JNIEnv* env, jobject, jlong handle, jobject rgbaOutBuffer, jint previewW, jint previewH
) {
    auto* stacker = reinterpret_cast<LongExposureYuvStacker*>(handle);
    if (!stacker || !rgbaOutBuffer) return;
    auto* outPtr = reinterpret_cast<uint8_t*>(env->GetDirectBufferAddress(rgbaOutBuffer));
    if (!outPtr) return;
    stacker->buildPreview(outPtr, previewW, previewH);
}

} // extern "C"
