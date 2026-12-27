#include "optica_core.h"

#include <algorithm>
#include <android/bitmap.h>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

namespace {

inline float soft_clamp(float v, float limit) {
    if (limit <= 1e-5f) return 0.0f;
    const float x = v / limit;
    return limit * (x / (1.0f + std::fabs(x) * 0.62f));
}

inline float skin_mask_weight(uint8_t r, uint8_t g, uint8_t b, float luma) {
    if (r <= g || g <= b) return 0.0f;
    const int rg = static_cast<int>(r) - static_cast<int>(g);
    const int rb = static_cast<int>(r) - static_cast<int>(b);
    if (rg < 8 || rg > 96 || rb < 16 || luma < 0.14f || luma > 0.90f) return 0.0f;
    const float w1 = optica::smoothstep(8.0f, 22.0f, static_cast<float>(rg)) *
        (1.0f - optica::smoothstep(74.0f, 96.0f, static_cast<float>(rg)));
    const float w2 = optica::smoothstep(16.0f, 32.0f, static_cast<float>(rb));
    return w1 * w2;
}

} // namespace

extern "C" {

OPTICA_EXPORT jint JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeGetHdVersion(JNIEnv*, jobject) {
    return 100;
}

/**
 * 3-band Laplacian DSLR + Google Pixel HD mastering engine.
 * - Band 1 (macro local contrast): crisp Pixel HDR++ tonal separation & 3D pop.
 * - Band 2 (mid clarity): edge-preserving structural depth with soft anti-halo clamp.
 * - Band 3 (fine micro-texture): Reflex organic texture & skin-pore fidelity (zero plastic halo).
 * - Strictly alpha-masked off blurred bokeh backgrounds when protectBokehBackground is true.
 */
OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeApplyHdMasteringBitmap(
    JNIEnv* env,
    jobject,
    jobject bitmap,
    jbyteArray alphaBytesOrNull,
    jint maskW,
    jint maskH,
    jboolean protectBokehBackground,
    jboolean isPortrait,
    jfloat zoomRatio,
    jfloat strength
) {
    if (!bitmap) return JNI_FALSE;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width < 16 || info.height < 16) {
        return JNI_FALSE;
    }

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    const int n = w * h;
    const int stride = static_cast<int>(info.stride);

    void* pixels_ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels_ptr) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels_ptr) {
        return JNI_FALSE;
    }
    auto* base = static_cast<uint8_t*>(pixels_ptr);

    std::vector<uint8_t> alpha_buf;
    const bool has_mask = alphaBytesOrNull != nullptr && maskW >= 8 && maskH >= 8 &&
        env->GetArrayLength(alphaBytesOrNull) >= (maskW * maskH);
    if (has_mask) {
        alpha_buf.resize(static_cast<size_t>(maskW) * maskH);
        env->GetByteArrayRegion(
            alphaBytesOrNull,
            0,
            static_cast<jsize>(alpha_buf.size()),
            reinterpret_cast<jbyte*>(alpha_buf.data())
        );
    }

    // Extract luminance [0..1]
    std::vector<float> luma(n);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = base + y * stride;
            float* lrow = luma.data() + y * w;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
            int x = 0;
            const float inv = 1.0f / 255.0f;
            const uint8x8_t wR = vdup_n_u8(77);
            const uint8x8_t wG = vdup_n_u8(150);
            const uint8x8_t wB = vdup_n_u8(29);
            const float32x4_t vInv = vdupq_n_f32(inv);
            for (; x + 8 <= w; x += 8) {
                const uint8x8x4_t px = vld4_u8(row + x * 4);
                uint16x8_t acc = vmull_u8(px.val[0], wR);
                acc = vmlal_u8(acc, px.val[1], wG);
                acc = vmlal_u8(acc, px.val[2], wB);
                uint16x8_t l16 = vshrq_n_u16(acc, 8);
                uint32x4_t lo32 = vmovl_u16(vget_low_u16(l16));
                uint32x4_t hi32 = vmovl_u16(vget_high_u16(l16));
                vst1q_f32(lrow + x, vmulq_f32(vcvtq_f32_u32(lo32), vInv));
                vst1q_f32(lrow + x + 4, vmulq_f32(vcvtq_f32_u32(hi32), vInv));
            }
            for (; x < w; ++x) {
                const uint8_t* p = row + x * 4;
                lrow[x] = static_cast<float>((77 * p[0] + 150 * p[1] + 29 * p[2]) >> 8) * inv;
            }
#else
            for (int x = 0; x < w; ++x) {
                const uint8_t* p = row + x * 4;
                lrow[x] = static_cast<float>((77 * p[0] + 150 * p[1] + 29 * p[2]) >> 8) / 255.0f;
            }
#endif
        }
    });

    // Multi-scale edge-preserving base layers via fast separable box means.
    std::vector<float> tmp(n);
    std::vector<float> b_fine(n);
    std::vector<float> b_mid(n);
    std::vector<float> b_macro(n);

    const int min_dim = std::min(w, h);
    const int r_fine = 1;
    const int r_mid = std::clamp(min_dim / 180, 3, 7);
    const int r_macro = std::clamp(min_dim / 48, 9, 22);

    optica_box_mean(luma.data(), tmp.data(), b_fine.data(), w, h, r_fine);
    optica_box_mean(luma.data(), tmp.data(), b_mid.data(), w, h, r_mid);
    optica_box_mean(luma.data(), tmp.data(), b_macro.data(), w, h, r_macro);

    const float z = std::clamp(zoomRatio, 0.6f, 20.0f);
    const float str = std::clamp(strength, 0.15f, 1.45f);
    const float zoom_boost = 1.0f + optica::smoothstep(1.2f, 5.0f, z) * 0.22f;

    // Hybrid DSLR micro-texture + Google Pixel local contrast gains.
    const float g_macro = (isPortrait ? 0.24f : 0.30f) * str;
    const float g_mid = (isPortrait ? 0.30f : 0.38f) * str;
    const float g_fine = (isPortrait ? 0.42f : 0.56f) * str * zoom_boost;

    const float fx_m = has_mask ? static_cast<float>(maskW - 1) / static_cast<float>(std::max(1, w - 1)) : 0.0f;
    const float fy_m = has_mask ? static_cast<float>(maskH - 1) / static_cast<float>(std::max(1, h - 1)) : 0.0f;

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* row = base + y * stride;
            const int row_idx = y * w;
            const int my = has_mask ? std::clamp(static_cast<int>(y * fy_m + 0.5f), 0, maskH - 1) : 0;
            const int mrow = my * maskW;

            for (int x = 0; x < w; ++x) {
                const int idx = row_idx + x;
                const float l0 = luma[idx];

                float mask_gain = 1.0f;
                if (protectBokehBackground && has_mask) {
                    const int mx = std::clamp(static_cast<int>(x * fx_m + 0.5f), 0, maskW - 1);
                    const float a = static_cast<float>(alpha_buf[mrow + mx]) / 255.0f;
                    // Strictly keep creamy optical bokeh noise-free while sharpening subject fully.
                    mask_gain = 0.08f + 0.92f * optica::smoothstep(0.28f, 0.78f, a);
                }

                uint8_t* p = row + x * 4;
                const uint8_t r_u = p[0];
                const uint8_t g_u = p[1];
                const uint8_t b_u = p[2];

                // Coring thresholds prevent boosting flat-sky or shadow sensor noise.
                const float d_fine = l0 - b_fine[idx];
                const float d_mid = b_fine[idx] - b_mid[idx];
                const float d_macro = b_mid[idx] - b_macro[idx];

                const float core_fine = optica::smoothstep(0.008f, 0.032f, std::fabs(d_fine));
                const float core_mid = optica::smoothstep(0.010f, 0.042f, std::fabs(d_mid));
                const float shadow_safe = 0.25f + 0.75f * optica::smoothstep(0.04f, 0.22f, l0);
                const float hi_safe = 1.0f - 0.55f * optica::smoothstep(0.84f, 0.98f, l0);

                // Skin-aware texture refinement: keep pores real & natural, avoid harsh crunch.
                const float skin_w = skin_mask_weight(r_u, g_u, b_u, l0);
                const float skin_fine = 1.0f - 0.36f * skin_w;
                const float skin_mid = 1.0f - 0.22f * skin_w;

                const float delta_fine = soft_clamp(d_fine * g_fine * core_fine * skin_fine, 0.085f);
                const float delta_mid = soft_clamp(d_mid * g_mid * core_mid * skin_mid, 0.070f);
                const float delta_macro = soft_clamp(d_macro * g_macro, 0.055f);

                const float total_d = (delta_fine + delta_mid + delta_macro) * shadow_safe * hi_safe * mask_gain;

                // Subtle Pixel-inspired local micro-contrast S-curve strictly on well-exposed subject tones.
                const float s_ref = l0 * l0 * (3.0f - 2.0f * l0);
                const float s_gain = (0.09f * str) * mask_gain * (1.0f - 0.35f * skin_w);
                const float l_target = optica::clamp01(l0 * (1.0f - s_gain) + s_ref * s_gain + total_d);

                // Apply luminance-ratio scaling to preserve chromatic purity and natural skin tones.
                const float l_safe = std::max(0.015f, l0);
                const float ratio = std::clamp(l_target / l_safe, 0.55f, 1.48f);

                const float nr = optica::clamp01((static_cast<float>(r_u) / 255.0f) * ratio);
                const float ng = optica::clamp01((static_cast<float>(g_u) / 255.0f) * ratio);
                const float nb = optica::clamp01((static_cast<float>(b_u) / 255.0f) * ratio);

                // Restrained vibrance lift on non-skin non-bokeh pixels for crisp Google Pixel depth.
                const float vib = 1.0f + (0.06f * str) * mask_gain * (1.0f - 0.72f * skin_w);
                const float lo = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb;
                p[0] = optica::clamp_u8(static_cast<int>(std::lround(optica::clamp01(lo + (nr - lo) * vib) * 255.0f)));
                p[1] = optica::clamp_u8(static_cast<int>(std::lround(optica::clamp01(lo + (ng - lo) * vib) * 255.0f)));
                p[2] = optica::clamp_u8(static_cast<int>(std::lround(optica::clamp01(lo + (nb - lo) * vib) * 255.0f)));
            }
        }
    });

    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

} // extern "C"
