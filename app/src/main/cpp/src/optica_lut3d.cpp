#include "optica_core.h"

#include <algorithm>
#include <android/bitmap.h>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <vector>

namespace {

constexpr int LUT_SIZE = 33;
constexpr int LUT_SLICE = LUT_SIZE * LUT_SIZE;

struct LookParams {
    float sat;
    float contrast;
    float brightness;
    float r_scale, g_scale, b_scale;
    float r_off, g_off, b_off;
    float matte;
    float rolloff;
    float contrast_s;
    float sh_r, sh_g, sh_b;
    float hi_r, hi_g, hi_b;
    float vig;
    float grain;
    bool mono;
    bool chrome_boost;
};

LookParams params_for_ordinal(int ordinal) {
    // Matches OpticaPhotoEffect ordinal order (0 = ORIGINAL, 1..10 = curated looks)
    switch (ordinal) {
        case 1: // LUMINA_GOLD
            return {1.08f, 1.04f, 0.024f, 1.06f, 1.02f, 0.90f, 0.024f, 0.008f, -0.024f, 0.035f, 0.18f, 0.14f, 0.018f, 0.006f, -0.022f, 0.055f, 0.028f, -0.038f, 0.14f, 0.018f, false, false};
        case 2: // VELVET_NOIR
            return {0.00f, 1.18f, 0.016f, 1.02f, 1.00f, 0.97f, 0.004f, 0.000f, -0.004f, 0.042f, 0.16f, 0.34f, 0.004f, 0.003f, 0.000f, 0.018f, 0.012f, -0.006f, 0.24f, 0.038f, true, false};
        case 3: // PASTEL_FILM
            return {0.86f, 0.96f, 0.047f, 1.04f, 1.02f, 0.96f, 0.031f, 0.031f, 0.020f, 0.058f, 0.22f, 0.10f, 0.006f, 0.016f, 0.014f, 0.042f, 0.026f, -0.016f, 0.10f, 0.030f, false, false};
        case 4: // TEAL_CINEMA
            return {0.96f, 1.10f, -0.008f, 1.03f, 1.00f, 1.04f, -0.020f, 0.012f, 0.031f, 0.032f, 0.15f, 0.26f, -0.042f, 0.016f, 0.046f, 0.062f, 0.018f, -0.036f, 0.22f, 0.026f, false, false};
        case 5: // SOLSTICE_WARM
            return {1.06f, 1.08f, 0.008f, 1.10f, 0.98f, 0.86f, 0.039f, 0.004f, -0.031f, 0.028f, 0.14f, 0.22f, 0.028f, -0.004f, -0.028f, 0.058f, 0.012f, -0.040f, 0.18f, 0.020f, false, false};
        case 6: // NORDIC_MIST
            return {0.72f, 0.98f, 0.035f, 0.94f, 0.99f, 1.07f, -0.008f, 0.016f, 0.047f, 0.052f, 0.20f, 0.12f, -0.026f, -0.004f, 0.038f, -0.010f, 0.010f, 0.028f, 0.14f, 0.018f, false, false};
        case 7: // MATCHA_SOFT
            return {0.82f, 0.95f, 0.039f, 0.96f, 1.05f, 0.90f, 0.016f, 0.035f, 0.008f, 0.050f, 0.18f, 0.10f, -0.020f, 0.022f, -0.016f, 0.022f, 0.032f, -0.018f, 0.12f, 0.024f, false, false};
        case 8: // MOODY_ESPRESSO
            return {0.78f, 1.14f, -0.039f, 1.04f, 0.99f, 0.92f, 0.031f, 0.016f, 0.000f, 0.044f, 0.24f, 0.30f, 0.014f, 0.000f, -0.018f, 0.036f, 0.016f, -0.012f, 0.28f, 0.028f, false, false};
        case 9: // ROSE_BLOOM
            return {0.92f, 0.97f, 0.039f, 1.07f, 0.98f, 1.01f, 0.039f, 0.012f, 0.024f, 0.048f, 0.20f, 0.10f, 0.022f, -0.008f, 0.018f, 0.048f, 0.016f, 0.014f, 0.12f, 0.020f, false, false};
        case 10: // CHROME_STREET
            return {1.12f, 1.16f, -0.016f, 1.05f, 1.00f, 0.98f, 0.008f, 0.000f, -0.008f, 0.022f, 0.16f, 0.36f, -0.018f, 0.002f, 0.026f, 0.038f, 0.018f, -0.022f, 0.20f, 0.032f, false, true};
        default:
            return {1.0f, 1.0f, 0.0f, 1.0f, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, false, false};
    }
}

inline float eval_tone(float v, const LookParams& p) {
    v = optica::clamp01(v);
    if (p.contrast_s > 0.001f) {
        const float sm = v * v * (3.0f - 2.0f * v);
        v = v + (sm - v) * p.contrast_s;
    }
    if (p.rolloff > 0.001f && v > 0.62f) {
        const float h = (v - 0.62f) / 0.38f;
        v = 0.62f + 0.38f * (h / (1.0f + h * p.rolloff * 1.45f));
    }
    v = p.matte + v * (1.0f - p.matte * 1.15f);
    return optica::clamp01(v);
}

// Builds a 33x33x33 RGB float 3D LUT cube for smooth zero-banding editorial color grading
std::vector<float> build_3d_lut(const LookParams& p) {
    std::vector<float> lut(LUT_SIZE * LUT_SIZE * LUT_SIZE * 3);
    const float inv = 1.0f / static_cast<float>(LUT_SIZE - 1);
    const float t_bias = (-0.5f * p.contrast + 0.5f) + p.brightness;

    for (int bi = 0; bi < LUT_SIZE; ++bi) {
        const float sb = bi * inv;
        for (int gi = 0; gi < LUT_SIZE; ++gi) {
            const float sg = gi * inv;
            for (int ri = 0; ri < LUT_SIZE; ++ri) {
                const float sr = ri * inv;
                float r, g, b;
                if (p.mono) {
                    const float lum = 0.33f * sr + 0.56f * sg + 0.11f * sb;
                    const float m = (lum - 0.5f) * p.contrast + 0.5f + p.brightness;
                    r = m * p.r_scale + p.r_off;
                    g = m * p.g_scale + p.g_off;
                    b = m * p.b_scale + p.b_off;
                } else {
                    const float lum0 = 0.2126f * sr + 0.7152f * sg + 0.0722f * sb;
                    const float tr = lum0 + (sr - lum0) * p.sat;
                    const float tg = lum0 + (sg - lum0) * p.sat;
                    const float tb = lum0 + (sb - lum0) * p.sat;
                    r = tr * p.contrast * p.r_scale + t_bias + p.r_off;
                    g = tg * p.contrast * p.g_scale + t_bias + p.g_off;
                    b = tb * p.contrast * p.b_scale + t_bias + p.b_off;
                }

                r = eval_tone(r, p);
                g = eval_tone(g, p);
                b = eval_tone(b, p);

                const float luma = 0.299f * r + 0.587f * g + 0.114f * b;
                const float sh_w = std::pow(1.0f - luma, 1.6f);
                const float hi_w = std::pow(luma, 1.5f);
                r += p.sh_r * sh_w + p.hi_r * hi_w;
                g += p.sh_g * sh_w + p.hi_g * hi_w;
                b += p.sh_b * sh_w + p.hi_b * hi_w;

                if (p.chrome_boost) {
                    const float mx = std::max(r, std::max(g, b));
                    const float mn = std::min(r, std::min(g, b));
                    const float sat = mx - mn;
                    const float boost = 0.14f * (1.0f - sat) * std::max(0.0f, 1.0f - std::abs(luma - 0.5f) * 1.4f);
                    r += (r - luma) * boost;
                    g += (g - luma) * boost;
                    b += (b - luma) * boost;
                }

                const int idx = (bi * LUT_SLICE + gi * LUT_SIZE + ri) * 3;
                lut[idx] = optica::clamp01(r);
                lut[idx + 1] = optica::clamp01(g);
                lut[idx + 2] = optica::clamp01(b);
            }
        }
    }
    return lut;
}

inline void sample_lut_trilinear(
    const float* lut,
    float r_norm,
    float g_norm,
    float b_norm,
    float& out_r,
    float& out_g,
    float& out_b
) {
    const float scale = static_cast<float>(LUT_SIZE - 1);
    const float rf = optica::clamp01(r_norm) * scale;
    const float gf = optica::clamp01(g_norm) * scale;
    const float bf = optica::clamp01(b_norm) * scale;

    const int r0 = std::min(static_cast<int>(rf), LUT_SIZE - 2);
    const int g0 = std::min(static_cast<int>(gf), LUT_SIZE - 2);
    const int b0 = std::min(static_cast<int>(bf), LUT_SIZE - 2);
    const float dr = rf - r0;
    const float dg = gf - g0;
    const float db = bf - b0;

    const int base000 = (b0 * LUT_SLICE + g0 * LUT_SIZE + r0) * 3;
    const int off_r = 3;
    const int off_g = LUT_SIZE * 3;
    const int off_b = LUT_SLICE * 3;

    const auto interp = [&](int c) -> float {
        const float c000 = lut[base000 + c];
        const float c100 = lut[base000 + off_r + c];
        const float c010 = lut[base000 + off_g + c];
        const float c110 = lut[base000 + off_g + off_r + c];
        const float c001 = lut[base000 + off_b + c];
        const float c101 = lut[base000 + off_b + off_r + c];
        const float c011 = lut[base000 + off_b + off_g + c];
        const float c111 = lut[base000 + off_b + off_g + off_r + c];

        const float c00 = c000 + (c100 - c000) * dr;
        const float c10 = c010 + (c110 - c010) * dr;
        const float c01 = c001 + (c101 - c001) * dr;
        const float c11 = c011 + (c111 - c011) * dr;
        const float c0 = c00 + (c10 - c00) * dg;
        const float c1 = c01 + (c11 - c01) * dg;
        return c0 + (c1 - c0) * db;
    };

    out_r = interp(0);
    out_g = interp(1);
    out_b = interp(2);
}

} // namespace

extern "C" {

OPTICA_EXPORT jint JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeGetLut3dVersion(JNIEnv*, jobject) {
    return 200;
}

OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeApplyPhotoEffectLut3d(
    JNIEnv* env,
    jobject,
    jobject bitmap,
    jint effectOrdinal
) {
    if (!bitmap || effectOrdinal <= 0 || effectOrdinal > 10) return JNI_FALSE;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width <= 0 || info.height <= 0) return JNI_FALSE;

    void* ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &ptr) != ANDROID_BITMAP_RESULT_SUCCESS || !ptr) return JNI_FALSE;

    const LookParams p = params_for_ordinal(effectOrdinal);
    const std::vector<float> lut = build_3d_lut(p);

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    const int stride = static_cast<int>(info.stride);
    auto* base = static_cast<uint8_t*>(ptr);

    const float hw = w * 0.5f;
    const float hh = h * 0.5f;
    const float inv_r = 1.0f / std::max(1.0f, std::sqrt(hw * hw + hh * hh));
    const uint64_t seed_base = static_cast<uint64_t>(effectOrdinal) * 2654435761ULL;

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* row = base + y * stride;
            const float dy = (static_cast<float>(y) - hh) * inv_r;
            const float dy2 = dy * dy;
            const uint64_t y_seed = seed_base ^ (static_cast<uint64_t>(y) * 374761393ULL);

            for (int x = 0; x < w; ++x) {
                uint8_t* px = row + x * 4;
                float r, g, b;
                sample_lut_trilinear(lut.data(), px[0] / 255.0f, px[1] / 255.0f, px[2] / 255.0f, r, g, b);

                if (p.vig > 0.001f) {
                    const float dx = (static_cast<float>(x) - hw) * inv_r;
                    const float d2 = dx * dx + dy2;
                    const float vig = 1.0f - p.vig * std::min(1.0f, std::max(0.0f, d2 - 0.18f) * 1.25f);
                    r *= vig;
                    g *= vig;
                    b *= vig;
                }

                if (p.grain > 0.001f) {
                    const float luma = 0.299f * r + 0.587f * g + 0.114f * b;
                    uint64_t hv = y_seed ^ (static_cast<uint64_t>(x) * 668265263ULL);
                    hv = (hv ^ (hv >> 13)) * 1274126177ULL;
                    const float n = (static_cast<float>((hv ^ (hv >> 16)) & 0xFFFFULL) / 32768.0f) - 1.0f;
                    const float mask = std::clamp(4.0f * luma * (1.0f - luma), 0.15f, 1.0f);
                    const float gv = n * p.grain * mask;
                    if (p.mono) {
                        r += gv;
                        g += gv;
                        b += gv;
                    } else {
                        r += gv * 1.02f;
                        g += gv * 0.96f;
                        b += gv * 0.92f;
                    }
                }

                px[0] = optica::clamp_u8(static_cast<int>(r * 255.0f + 0.5f));
                px[1] = optica::clamp_u8(static_cast<int>(g * 255.0f + 0.5f));
                px[2] = optica::clamp_u8(static_cast<int>(b * 255.0f + 0.5f));
            }
        }
    });

    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

} // extern "C"
