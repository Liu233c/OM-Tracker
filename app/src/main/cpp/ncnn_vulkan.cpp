#include <jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <cstring>
#include <mutex>
#include <string>

#include "net.h"
#include "gpu.h"

#define LOG_TAG "OMTrackerNCNN"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

std::once_flag g_vk_init_flag;
int g_gpu_count = 0;

void ensureGpuInit() {
    std::call_once(g_vk_init_flag, []() {
        ncnn::create_gpu_instance();
        g_gpu_count = ncnn::get_gpu_count();
        LOGI("Vulkan GPU instance initialized: gpu_count=%d", g_gpu_count);
    });
}

struct NcnnHolder {
    ncnn::Net net;
    bool usingVulkan = false;
    int threads = 3;
};

static bool copyMatToJavaFloatArray(JNIEnv* env, const ncnn::Mat& mat, jfloatArray dstArr, int expectedFloats) {
    if (mat.empty()) return false;
    const int hw = mat.w * mat.h;
    const int c = mat.c;
    const int total = hw * c;
    if (total < expectedFloats) return false;

    jfloat* dst = env->GetFloatArrayElements(dstArr, nullptr);
    if (!dst) return false;

    int remaining = expectedFloats;
    int offset = 0;
    for (int q = 0; q < c && remaining > 0; ++q) {
        const float* src = mat.channel(q);
        const int n = remaining < hw ? remaining : hw;
        std::memcpy(dst + offset, src, static_cast<size_t>(n) * sizeof(float));
        offset += n;
        remaining -= n;
    }
    env->ReleaseFloatArrayElements(dstArr, dst, 0);
    return true;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_liu233_omtracker_NcnnVulkanRunner_nativeIsVulkanAvailable(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    ensureGpuInit();
    return g_gpu_count > 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_liu233_omtracker_NcnnVulkanRunner_nativeLoadModel(
        JNIEnv* env, jclass /*clazz*/,
        jobject jAssetManager, jstring jParamAsset, jstring jBinAsset,
        jboolean useVulkan, jint numThreads) {
    AAssetManager* mgr = AAssetManager_fromJava(env, jAssetManager);
    if (!mgr) return 0L;

    const char* paramStr = env->GetStringUTFChars(jParamAsset, nullptr);
    const char* binStr = env->GetStringUTFChars(jBinAsset, nullptr);
    if (!paramStr || !binStr) {
        if (paramStr) env->ReleaseStringUTFChars(jParamAsset, paramStr);
        if (binStr) env->ReleaseStringUTFChars(jBinAsset, binStr);
        return 0L;
    }

    std::string paramName(paramStr);
    std::string binName(binStr);
    env->ReleaseStringUTFChars(jParamAsset, paramStr);
    env->ReleaseStringUTFChars(jBinAsset, binStr);

    bool wantVk = (useVulkan == JNI_TRUE);
    if (wantVk) {
        ensureGpuInit();
        if (g_gpu_count <= 0) wantVk = false;
    }

    auto* holder = new NcnnHolder();
    holder->threads = (numThreads < 1) ? 1 : (numThreads > 4 ? 4 : numThreads);
    holder->usingVulkan = wantVk;

    holder->net.opt.use_vulkan_compute = wantVk;
    holder->net.opt.use_fp16_packed = true;
    holder->net.opt.use_fp16_storage = true;
    holder->net.opt.use_fp16_arithmetic = true;
    holder->net.opt.use_packing_layout = true;
    holder->net.opt.num_threads = holder->threads;
    holder->net.opt.lightmode = true;

    int rp = holder->net.load_param(mgr, paramName.c_str());
    int rb = (rp == 0) ? holder->net.load_model(mgr, binName.c_str()) : -1;
    if (rp != 0 || rb != 0) {
        LOGW("Failed to load NCNN model %s (rp=%d, rb=%d, vk=%d)", paramName.c_str(), rp, rb, wantVk ? 1 : 0);
        delete holder;
        return 0L;
    }

    LOGI("Loaded NCNN model %s (vulkan=%d, threads=%d)", paramName.c_str(), wantVk ? 1 : 0, holder->threads);
    return reinterpret_cast<jlong>(holder);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_liu233_omtracker_NcnnVulkanRunner_nativeIsUsingVulkan(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle == 0L) return JNI_FALSE;
    auto* holder = reinterpret_cast<NcnnHolder*>(handle);
    return holder->usingVulkan ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_liu233_omtracker_NcnnVulkanRunner_nativeRunVitTrack(
        JNIEnv* env, jclass /*clazz*/, jlong handle,
        jobject jTplBuf, jobject jSearchBuf,
        jfloatArray jOut0, jfloatArray jOut1, jfloatArray jOut2) {
    if (handle == 0L) return JNI_FALSE;
    auto* holder = reinterpret_cast<NcnnHolder*>(handle);

    auto* tplPtr = static_cast<float*>(env->GetDirectBufferAddress(jTplBuf));
    auto* searchPtr = static_cast<float*>(env->GetDirectBufferAddress(jSearchBuf));
    if (!tplPtr || !searchPtr) return JNI_FALSE;

    // Direct FloatBuffers are NCHW contiguous: cstep == w * h
    ncnn::Mat in0(128, 128, 3, tplPtr);
    ncnn::Mat in1(256, 256, 3, searchPtr);

    ncnn::Extractor ex = holder->net.create_extractor();
    ex.set_light_mode(true);
    ex.input("in0", in0);
    ex.input("in1", in1);

    ncnn::Mat out0, out1, out2;
    if (ex.extract("out0", out0) != 0) return JNI_FALSE;
    if (ex.extract("out1", out1) != 0) return JNI_FALSE;
    if (ex.extract("out2", out2) != 0) return JNI_FALSE;

    bool ok = copyMatToJavaFloatArray(env, out0, jOut0, 256)
           && copyMatToJavaFloatArray(env, out1, jOut1, 512)
           && copyMatToJavaFloatArray(env, out2, jOut2, 512);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_liu233_omtracker_NcnnVulkanRunner_nativeRunFear(
        JNIEnv* env, jclass /*clazz*/, jlong handle,
        jobject jTplBuf, jobject jSearchBuf,
        jfloatArray jOutBbox, jfloatArray jOutCls) {
    if (handle == 0L) return JNI_FALSE;
    auto* holder = reinterpret_cast<NcnnHolder*>(handle);

    auto* tplPtr = static_cast<float*>(env->GetDirectBufferAddress(jTplBuf));
    auto* searchPtr = static_cast<float*>(env->GetDirectBufferAddress(jSearchBuf));
    if (!tplPtr || !searchPtr) return JNI_FALSE;

    ncnn::Mat in0(128, 128, 3, tplPtr);
    ncnn::Mat in1(256, 256, 3, searchPtr);

    ncnn::Extractor ex = holder->net.create_extractor();
    ex.set_light_mode(true);
    ex.input("in0", in0);
    ex.input("in1", in1);

    ncnn::Mat out0, out1;
    if (ex.extract("out0", out0) != 0) return JNI_FALSE;
    if (ex.extract("out1", out1) != 0) return JNI_FALSE;

    bool ok = copyMatToJavaFloatArray(env, out0, jOutBbox, 1024)
           && copyMatToJavaFloatArray(env, out1, jOutCls, 256);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_liu233_omtracker_NcnnVulkanRunner_nativeDestroy(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    if (handle != 0L) {
        auto* holder = reinterpret_cast<NcnnHolder*>(handle);
        delete holder;
    }
}
