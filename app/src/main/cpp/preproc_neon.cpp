#include <jni.h>
#include <cstdint>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define HAS_NEON 1
#else
#define HAS_NEON 0
#endif

extern "C" {

/**
 * Hardware-vectorized RGBA u8 -> NCHW float32 with ImageNet normalization (VitTrack).
 * Reads directly from Direct ByteBuffer (including GLES3 PBO mapped memory)
 * and writes directly into Direct FloatBuffer (zero intermediate array copies).
 */
JNIEXPORT void JNICALL
Java_com_liu233_omtracker_NativePreproc_rgbaToNchwNorm(
    JNIEnv* env, jclass,
    jobject srcByteBuf, jobject dstFloatBuf, jint pixelCount
) {
    auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcByteBuf));
    auto* dst = static_cast<float*>(env->GetDirectBufferAddress(dstFloatBuf));
    if (!src || !dst || pixelCount <= 0) return;

    const int n = static_cast<int>(pixelCount);
    float* dstR = dst;
    float* dstG = dst + n;
    float* dstB = dst + 2 * n;

    constexpr float scaleR = 1.0f / (255.0f * 0.229f);
    constexpr float scaleG = 1.0f / (255.0f * 0.224f);
    constexpr float scaleB = 1.0f / (255.0f * 0.225f);
    constexpr float biasR  = -0.485f / 0.229f;
    constexpr float biasG  = -0.456f / 0.224f;
    constexpr float biasB  = -0.406f / 0.225f;

    int i = 0;
#if HAS_NEON
    const float32x4_t vScaleR = vdupq_n_f32(scaleR);
    const float32x4_t vScaleG = vdupq_n_f32(scaleG);
    const float32x4_t vScaleB = vdupq_n_f32(scaleB);
    const float32x4_t vBiasR  = vdupq_n_f32(biasR);
    const float32x4_t vBiasG  = vdupq_n_f32(biasG);
    const float32x4_t vBiasB  = vdupq_n_f32(biasB);

    for (; i + 16 <= n; i += 16) {
        uint8x16x4_t rgba = vld4q_u8(src + i * 4);

        uint16x8_t rLo = vmovl_u8(vget_low_u8(rgba.val[0]));
        uint16x8_t rHi = vmovl_u8(vget_high_u8(rgba.val[0]));
        uint16x8_t gLo = vmovl_u8(vget_low_u8(rgba.val[1]));
        uint16x8_t gHi = vmovl_u8(vget_high_u8(rgba.val[1]));
        uint16x8_t bLo = vmovl_u8(vget_low_u8(rgba.val[2]));
        uint16x8_t bHi = vmovl_u8(vget_high_u8(rgba.val[2]));

        vst1q_f32(dstR + i,      vfmaq_f32(vBiasR, vcvtq_f32_u32(vmovl_u16(vget_low_u16(rLo))),  vScaleR));
        vst1q_f32(dstR + i + 4,  vfmaq_f32(vBiasR, vcvtq_f32_u32(vmovl_u16(vget_high_u16(rLo))), vScaleR));
        vst1q_f32(dstR + i + 8,  vfmaq_f32(vBiasR, vcvtq_f32_u32(vmovl_u16(vget_low_u16(rHi))),  vScaleR));
        vst1q_f32(dstR + i + 12, vfmaq_f32(vBiasR, vcvtq_f32_u32(vmovl_u16(vget_high_u16(rHi))), vScaleR));

        vst1q_f32(dstG + i,      vfmaq_f32(vBiasG, vcvtq_f32_u32(vmovl_u16(vget_low_u16(gLo))),  vScaleG));
        vst1q_f32(dstG + i + 4,  vfmaq_f32(vBiasG, vcvtq_f32_u32(vmovl_u16(vget_high_u16(gLo))), vScaleG));
        vst1q_f32(dstG + i + 8,  vfmaq_f32(vBiasG, vcvtq_f32_u32(vmovl_u16(vget_low_u16(gHi))),  vScaleG));
        vst1q_f32(dstG + i + 12, vfmaq_f32(vBiasG, vcvtq_f32_u32(vmovl_u16(vget_high_u16(gHi))), vScaleG));

        vst1q_f32(dstB + i,      vfmaq_f32(vBiasB, vcvtq_f32_u32(vmovl_u16(vget_low_u16(bLo))),  vScaleB));
        vst1q_f32(dstB + i + 4,  vfmaq_f32(vBiasB, vcvtq_f32_u32(vmovl_u16(vget_high_u16(bLo))), vScaleB));
        vst1q_f32(dstB + i + 8,  vfmaq_f32(vBiasB, vcvtq_f32_u32(vmovl_u16(vget_low_u16(bHi))),  vScaleB));
        vst1q_f32(dstB + i + 12, vfmaq_f32(vBiasB, vcvtq_f32_u32(vmovl_u16(vget_high_u16(bHi))), vScaleB));
    }
#endif
    for (; i < n; ++i) {
        const int p = i * 4;
        dstR[i] = src[p]     * scaleR + biasR;
        dstG[i] = src[p + 1] * scaleG + biasG;
        dstB[i] = src[p + 2] * scaleB + biasB;
    }
}

/**
 * Hardware-vectorized RGBA u8 -> NCHW BGR float32 [0..255] (NanoTrack v3).
 */
JNIEXPORT void JNICALL
Java_com_liu233_omtracker_NativePreproc_rgbaToNchwBgr255(
    JNIEnv* env, jclass,
    jobject srcByteBuf, jobject dstFloatBuf, jint pixelCount
) {
    auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcByteBuf));
    auto* dst = static_cast<float*>(env->GetDirectBufferAddress(dstFloatBuf));
    if (!src || !dst || pixelCount <= 0) return;

    const int n = static_cast<int>(pixelCount);
    float* dstB = dst;
    float* dstG = dst + n;
    float* dstR = dst + 2 * n;

    int i = 0;
#if HAS_NEON
    for (; i + 16 <= n; i += 16) {
        uint8x16x4_t rgba = vld4q_u8(src + i * 4);

        uint16x8_t rLo = vmovl_u8(vget_low_u8(rgba.val[0]));
        uint16x8_t rHi = vmovl_u8(vget_high_u8(rgba.val[0]));
        uint16x8_t gLo = vmovl_u8(vget_low_u8(rgba.val[1]));
        uint16x8_t gHi = vmovl_u8(vget_high_u8(rgba.val[1]));
        uint16x8_t bLo = vmovl_u8(vget_low_u8(rgba.val[2]));
        uint16x8_t bHi = vmovl_u8(vget_high_u8(rgba.val[2]));

        vst1q_f32(dstB + i,      vcvtq_f32_u32(vmovl_u16(vget_low_u16(bLo))));
        vst1q_f32(dstB + i + 4,  vcvtq_f32_u32(vmovl_u16(vget_high_u16(bLo))));
        vst1q_f32(dstB + i + 8,  vcvtq_f32_u32(vmovl_u16(vget_low_u16(bHi))));
        vst1q_f32(dstB + i + 12, vcvtq_f32_u32(vmovl_u16(vget_high_u16(bHi))));

        vst1q_f32(dstG + i,      vcvtq_f32_u32(vmovl_u16(vget_low_u16(gLo))));
        vst1q_f32(dstG + i + 4,  vcvtq_f32_u32(vmovl_u16(vget_high_u16(gLo))));
        vst1q_f32(dstG + i + 8,  vcvtq_f32_u32(vmovl_u16(vget_low_u16(gHi))));
        vst1q_f32(dstG + i + 12, vcvtq_f32_u32(vmovl_u16(vget_high_u16(gHi))));

        vst1q_f32(dstR + i,      vcvtq_f32_u32(vmovl_u16(vget_low_u16(rLo))));
        vst1q_f32(dstR + i + 4,  vcvtq_f32_u32(vmovl_u16(vget_high_u16(rLo))));
        vst1q_f32(dstR + i + 8,  vcvtq_f32_u32(vmovl_u16(vget_low_u16(rHi))));
        vst1q_f32(dstR + i + 12, vcvtq_f32_u32(vmovl_u16(vget_high_u16(rHi))));
    }
#endif
    for (; i < n; ++i) {
        const int p = i * 4;
        dstB[i] = static_cast<float>(src[p + 2]);
        dstG[i] = static_cast<float>(src[p + 1]);
        dstR[i] = static_cast<float>(src[p]);
    }
}

} // extern "C"
