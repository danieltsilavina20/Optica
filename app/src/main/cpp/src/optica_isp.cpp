#include "optica_core.h"

#include <algorithm>
#include <android/bitmap.h>
#include <cmath>
#include <jni.h>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

namespace {

// Leica-inspired filmic curve preserving shadow detail & smooth highlight shoulder
inline float filmic_curve(float x, float highlight_recover) {
    if (x <= 0.0f) return 0.0f;
    const float shoulder = 0.42f + highlight_recover * 0.45f;
    const float num = x * (2.10f * x + shoulder);
    const float den = x * (2.10f * x + shoulder + 0.24f) + shoulder;
    return optica::clamp01(num / (den > 1e-5f ? den : 1e-5f));
}

inline int percentile_from_hist(const int hist[256], int total, float frac) {
    if (total <= 0) return 128;
    const int target = std::clamp(static_cast<int>(total * frac), 1, total);
    int acc = 0;
    for (int i = 0; i < 256; ++i) {
        acc += hist[i];
        if (acc >= target) return i;
    }
    return 255;
}

} // namespace

extern "C" {

OPTICA_EXPORT jint JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeGetIspVersion(JNIEnv*, jobject) {
    return 200;
}

OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeProcessIspMastering(
    JNIEnv* env,
    jobject,
    jobject bitmap,
    jfloat shadowLiftParam,
    jfloat highlightRecoverParam,
    jfloat sharpenParam,
    jfloat warmthParam,
    jfloat saturationParam,
    jboolean isFront,
    jboolean applyVignette
) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width < 16 || info.height < 16) {
        return JNI_FALSE;
    }

    void* pixels_ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels_ptr) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels_ptr) {
        return JNI_FALSE;
    }

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    const int stride = static_cast<int>(info.stride);
    auto* base = static_cast<uint8_t*>(pixels_ptr);

    const float* s2l = optica_srgb_to_linear_lut();
    const uint8_t* l2s = optica_linear_to_srgb_lut();

    // 1. Fast sampled luminance histogram for scene-adaptive HDR mastering
    int hist[256] = {0};
    const int step_y = std::max(1, h / 96);
    const int step_x = std::max(1, w / 96);
    int samples = 0;
    double luma_sum = 0.0;

    for (int y = 0; y < h; y += step_y) {
        const uint8_t* row = base + y * stride;
        for (int x = 0; x < w; x += step_x) {
            const uint8_t* p = row + x * 4;
            const int l = (77 * p[0] + 150 * p[1] + 29 * p[2]) >> 8;
            hist[std::clamp(l, 0, 255)]++;
            luma_sum += l;
            samples++;
        }
    }

    const float mean_luma = (samples > 0) ? static_cast<float>(luma_sum / (samples * 255.0)) : 0.44f;
    const float p05 = static_cast<float>(percentile_from_hist(hist, samples, 0.05f)) / 255.0f;
    const float p95 = static_cast<float>(percentile_from_hist(hist, samples, 0.95f)) / 255.0f;

    const float adapt_shadow = std::clamp(
        shadowLiftParam * 0.55f + (0.42f - mean_luma) * 0.36f + std::max(0.0f, 0.08f - p05) * 0.45f,
        0.04f,
        0.28f
    );
    const float adapt_hi = std::clamp(
        highlightRecoverParam * 0.60f + std::max(0.0f, p95 - 0.82f) * 0.55f + 0.05f,
        0.06f,
        0.32f
    );

    // Precompute normalized linear-light filmic tone LUT (4097 entries)
    // Dividing by filmic_curve(1.04) restores bright sparkling whites instead of dulling highlights at 0.778!
    const float white_point = std::max(0.10f, filmic_curve(1.04f, adapt_hi));
    const float inv_wp = 1.0f / white_point;
    std::vector<float> tone_lut(4097);
    for (int i = 0; i <= 4096; ++i) {
        const float x = static_cast<float>(i) / 4096.0f;
        // Shadow toe recovery without lifting pure black noise floor
        const float lifted = x + adapt_shadow * x * std::pow(1.0f - x, 2.0f) * 2.4f;
        // White-point-normalized filmic shoulder (preserves bright skies & crisp highlights)
        const float mapped = optica::clamp01(filmic_curve(lifted * 1.04f, adapt_hi) * inv_wp);
        // Gentle S-curve midtone snap for Leica/GCam dimensional depth
        const float s = mapped * mapped * (3.0f - 2.0f * mapped);
        const float sw = 0.18f * optica::clamp01((mapped - 0.08f) / 0.36f);
        tone_lut[i] = optica::clamp01(mapped * (1.0f - sw) + s * sw);
    }

    // Build compact luma buffer for zero-artifact edge-aware detail extraction
    const int n = w * h;
    std::vector<uint8_t> luma(n);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = base + y * stride;
            uint8_t* lrow = luma.data() + y * w;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
            int x = 0;
            const uint8x8_t wR = vdup_n_u8(77);
            const uint8x8_t wG = vdup_n_u8(150);
            const uint8x8_t wB = vdup_n_u8(29);
            for (; x + 8 <= w; x += 8) {
                const uint8x8x4_t px = vld4_u8(row + x * 4);
                uint16x8_t acc = vmull_u8(px.val[0], wR);
                acc = vmlal_u8(acc, px.val[1], wG);
                acc = vmlal_u8(acc, px.val[2], wB);
                vst1_u8(lrow + x, vshrn_n_u16(acc, 8));
            }
            for (; x < w; ++x) {
                const uint8_t* p = row + x * 4;
                lrow[x] = static_cast<uint8_t>((77 * p[0] + 150 * p[1] + 29 * p[2]) >> 8);
            }
#else
            for (int x = 0; x < w; ++x) {
                const uint8_t* p = row + x * 4;
                lrow[x] = static_cast<uint8_t>((77 * p[0] + 150 * p[1] + 29 * p[2]) >> 8);
            }
#endif
        }
    });

    const float sharp_gain = std::clamp(sharpenParam * (isFront ? 0.72f : 1.0f), 0.12f, 0.52f);
    const float warmth_r = std::clamp(warmthParam, 0.96f, 1.06f);
    const float warmth_b = 1.0f / std::sqrt(warmth_r);
    const float base_sat = std::clamp(saturationParam, 0.92f, 1.14f);
    const float inv_hw = 1.0f / std::max(1.0f, w * 0.5f);
    const float inv_hh = 1.0f / std::max(1.0f, h * 0.5f);
    const float edge_span = (mean_luma < 0.30f) ? 46.0f : 34.0f;
    const float inv_edge = 1.0f / edge_span;
    const float dn_strength = (mean_luma < 0.30f) ? 0.52f : (isFront ? 0.40f : 0.30f);

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* row = base + y * stride;
            const uint8_t* l_cur = luma.data() + y * w;
            const uint8_t* l_up = luma.data() + std::max(0, y - 1) * w;
            const uint8_t* l_dn = luma.data() + std::min(h - 1, y + 1) * w;
            const float ny = (static_cast<float>(y) - h * 0.5f) * inv_hh;
            const float ny2 = ny * ny;

            for (int x = 0; x < w; ++x) {
                uint8_t* p = row + x * 4;
                const int r_in = p[0];
                const int g_in = p[1];
                const int b_in = p[2];

                const int lc = l_cur[x];
                const int ll = l_cur[std::max(0, x - 1)];
                const int lr = l_cur[std::min(w - 1, x + 1)];
                const int lu = l_up[x];
                const int ld = l_dn[x];

                // Edge-aware 5-tap luma denoise
                float ws = 1.0f;
                float ls = static_cast<float>(lc);
                const auto accumulate = [&](int v) {
                    const float d = static_cast<float>(std::abs(v - lc));
                    if (d < edge_span) {
                        const float wt = (1.0f - d * inv_edge) * dn_strength;
                        ls += static_cast<float>(v) * wt;
                        ws += wt;
                    }
                };
                accumulate(ll);
                accumulate(lr);
                accumulate(lu);
                accumulate(ld);
                const float l_smooth = ls / ws;

                // Cored micro-contrast detail (zero noise amplification in flat skies/skin)
                const float lap = static_cast<float>(lc) - 0.25f * static_cast<float>(ll + lr + lu + ld);
                const float abs_lap = std::abs(lap);
                float sharp_lin = 0.0f;
                if (abs_lap > 3.0f) {
                    const float g_w = optica::clamp01((abs_lap - 3.0f) / 14.0f) * sharp_gain;
                    sharp_lin = std::clamp((lap * g_w) / 255.0f, -0.055f, 0.055f);
                }

                // Linear-light tone curve + warmth balance
                const float rl = s2l[r_in] * warmth_r;
                const float gl = s2l[g_in];
                const float bl = s2l[b_in] * warmth_b;
                const float lin_l = std::max(1e-5f, 0.2126f * rl + 0.7152f * gl + 0.0722f * bl);

                const int idx_l = std::clamp(static_cast<int>(s2l[std::clamp(static_cast<int>(l_smooth), 0, 255)] * 4096.0f), 0, 4096);
                const float target_l = optica::clamp01(tone_lut[idx_l] + sharp_lin);
                const float scale = target_l / lin_l;

                float ro = rl * scale;
                float go = gl * scale;
                float bo = bl * scale;

                // Skin-protecting vibrance (avoids neon reds / clipped skin tones)
                const bool skin_like = r_in > g_in && g_in > b_in &&
                    (r_in - g_in) >= 10 && (r_in - g_in) <= 88 &&
                    (r_in - b_in) >= 18 && lc >= 42 && lc <= 230;
                const float max_c = std::max(ro, std::max(go, bo));
                const float min_c = std::min(ro, std::min(go, bo));
                const float sat_norm = (max_c > 1e-4f) ? (max_c - min_c) / max_c : 0.0f;
                const float hi_desat = 1.0f - 0.18f * optica::smoothstep(0.72f, 1.0f, target_l);
                const float vib = skin_like ? 1.015f : std::clamp((base_sat + 0.04f - sat_norm * 0.08f) * hi_desat, 0.90f, 1.12f);

                const float l_out = 0.2126f * ro + 0.7152f * go + 0.0722f * bo;
                ro = l_out + (ro - l_out) * vib;
                go = l_out + (go - l_out) * vib;
                bo = l_out + (bo - l_out) * vib;

                if (applyVignette) {
                    const float nx = (static_cast<float>(x) - w * 0.5f) * inv_hw;
                    const float dist2 = nx * nx + ny2;
                    const float ex = std::max(0.0f, dist2 - 0.52f);
                    const float vig = std::clamp(1.0f - ex * 0.055f, 0.92f, 1.0f);
                    ro *= vig;
                    go *= vig;
                    bo *= vig;
                }

                p[0] = l2s[std::clamp(static_cast<int>(ro * 4096.0f + 0.5f), 0, 4096)];
                p[1] = l2s[std::clamp(static_cast<int>(go * 4096.0f + 0.5f), 0, 4096)];
                p[2] = l2s[std::clamp(static_cast<int>(bo * 4096.0f + 0.5f), 0, 4096)];
            }
        }
    });

    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

} // extern "C"
