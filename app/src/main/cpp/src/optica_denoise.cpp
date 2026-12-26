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

extern "C" {

OPTICA_EXPORT jint JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeGetDenoiseVersion(JNIEnv*, jobject) {
    return 200;
}

/**
 * Edge-preserving YCbCr bilateral chroma & gentle luma denoise:
 * crushes ugly color speckles in shadows (Night / UW / Tele5x / indoor Bokeh)
 * while keeping fine luminance texture (hair, eyes, fabric) crisp.
 */
OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeApplyChromaLumaDenoise(
    JNIEnv* env,
    jobject,
    jobject bitmap,
    jfloat chromaStrength,
    jfloat lumaStrength
) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width < 16 || info.height < 16) return JNI_FALSE;

    void* ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &ptr) != ANDROID_BITMAP_RESULT_SUCCESS || !ptr) return JNI_FALSE;

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    const int stride = static_cast<int>(info.stride);
    auto* base = static_cast<uint8_t*>(ptr);
    const int n = w * h;

    std::vector<float> y_buf(n), y_norm(n), cb_buf(n), cr_buf(n);
    std::vector<float> cb_norm(n), cr_norm(n), cb_out(n), cr_out(n);

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = base + y * stride;
            const int off = y * w;
            int x = 0;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
            const float32x4_t v_zero = vdupq_n_f32(0.0f);
            const float32x4_t v_one = vdupq_n_f32(1.0f);
            const float32x4_t v_half = vdupq_n_f32(0.5f);
            const float inv255 = 1.0f / 255.0f;
            for (; x + 8 <= w; x += 8) {
                const uint8x8x4_t px = vld4_u8(row + x * 4);
                const uint16x8_t r16 = vmovl_u8(px.val[0]);
                const uint16x8_t g16 = vmovl_u8(px.val[1]);
                const uint16x8_t b16 = vmovl_u8(px.val[2]);
                auto emit4 = [&](uint16x4_t r4, uint16x4_t g4, uint16x4_t b4, int dst_x) {
                    const float32x4_t rf = vcvtq_f32_u32(vmovl_u16(r4));
                    const float32x4_t gf = vcvtq_f32_u32(vmovl_u16(g4));
                    const float32x4_t bf = vcvtq_f32_u32(vmovl_u16(b4));
                    const float32x4_t yv = vmlaq_n_f32(vmlaq_n_f32(vmulq_n_f32(rf, 0.299f), gf, 0.587f), bf, 0.114f);
                    const float32x4_t cbv = vmlaq_n_f32(vmlaq_n_f32(vmulq_n_f32(rf, -0.168736f), gf, -0.331264f), bf, 0.5f);
                    const float32x4_t crv = vmlaq_n_f32(vmlaq_n_f32(vmulq_n_f32(rf, 0.5f), gf, -0.418688f), bf, -0.081312f);
                    vst1q_f32(y_buf.data() + off + dst_x, yv);
                    vst1q_f32(cb_buf.data() + off + dst_x, cbv);
                    vst1q_f32(cr_buf.data() + off + dst_x, crv);
                    vst1q_f32(y_norm.data() + off + dst_x, vminq_f32(v_one, vmaxq_f32(v_zero, vmulq_n_f32(yv, inv255))));
                    vst1q_f32(cb_norm.data() + off + dst_x, vminq_f32(v_one, vmaxq_f32(v_zero, vmlaq_n_f32(v_half, cbv, inv255))));
                    vst1q_f32(cr_norm.data() + off + dst_x, vminq_f32(v_one, vmaxq_f32(v_zero, vmlaq_n_f32(v_half, crv, inv255))));
                };
                emit4(vget_low_u16(r16), vget_low_u16(g16), vget_low_u16(b16), x);
                emit4(vget_high_u16(r16), vget_high_u16(g16), vget_high_u16(b16), x + 4);
            }
#endif
            for (; x < w; ++x) {
                const float r = row[x * 4];
                const float g = row[x * 4 + 1];
                const float b = row[x * 4 + 2];
                const float yv = 0.299f * r + 0.587f * g + 0.114f * b;
                const float cbv = -0.168736f * r - 0.331264f * g + 0.5f * b;
                const float crv = 0.5f * r - 0.418688f * g - 0.081312f * b;
                y_buf[off + x] = yv;
                y_norm[off + x] = optica::clamp01(yv / 255.0f);
                cb_buf[off + x] = cbv;
                cr_buf[off + x] = crv;
                cb_norm[off + x] = optica::clamp01(cbv / 255.0f + 0.5f);
                cr_norm[off + x] = optica::clamp01(crv / 255.0f + 0.5f);
            }
        }
    });

    const float c_str = std::clamp(chromaStrength, 0.0f, 0.75f);
    const float l_str = std::clamp(lumaStrength, 0.0f, 0.35f);

    // Gentle edge-preserving guided smooth on chroma channels only (normalized [0,1] for optica_guided_filter)
    if (c_str > 0.02f) {
        const float eps = (16.0f + c_str * 44.0f) / (255.0f * 255.0f);
        const int radius = 2;
        optica_guided_filter(y_norm.data(), cb_norm.data(), cb_out.data(), w, h, radius, eps);
        optica_guided_filter(y_norm.data(), cr_norm.data(), cr_out.data(), w, h, radius, eps);
    }

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* row = base + y * stride;
            const int off = y * w;
            const int off_u = std::max(0, y - 1) * w;
            const int off_d = std::min(h - 1, y + 1) * w;
            for (int x = 0; x < w; ++x) {
                const int i = off + x;
                const float y_c = y_buf[i];

                // Very light 5-tap edge-aware luma denoise gated to genuinely dark, flat pixels
                float y_final = y_c;
                if (l_str > 0.02f) {
                    const float shadow_gate = 1.0f - 0.72f * optica::smoothstep(48.0f, 165.0f, y_c);
                    const float eff_l = l_str * shadow_gate;
                    const float thresh = 7.0f + eff_l * 14.0f;
                    float ws = 1.0f, ys = y_c;
                    const auto add = [&](float v) {
                        const float d = std::abs(v - y_c);
                        if (d < thresh) {
                            const float wt = (1.0f - d / thresh) * eff_l;
                            ys += v * wt;
                            ws += wt;
                        }
                    };
                    add(y_buf[off + std::max(0, x - 1)]);
                    add(y_buf[off + std::min(w - 1, x + 1)]);
                    add(y_buf[off_u + x]);
                    add(y_buf[off_d + x]);
                    y_final = ys / ws;
                }

                // GCam-style chroma-first shadow suppression crushes zoom/night color speckles cleanly
                // while keeping well-lit subjects (skin, foliage, sky gradients) crisp and natural
                const float cb_sm = (cb_out[i] - 0.5f) * 255.0f;
                const float cr_sm = (cr_out[i] - 0.5f) * 255.0f;
                const float shadow_boost = 1.0f + 0.25f * (1.0f - optica::smoothstep(24.0f, 110.0f, y_c));
                const float c_blend = std::clamp(
                    c_str * shadow_boost * (1.0f - 0.42f * (y_c / 255.0f)),
                    0.0f,
                    0.82f
                );
                const float cb_val = (c_str > 0.02f)
                    ? (cb_buf[i] + (cb_sm - cb_buf[i]) * c_blend)
                    : cb_buf[i];
                const float cr_val = (c_str > 0.02f)
                    ? (cr_buf[i] + (cr_sm - cr_buf[i]) * c_blend)
                    : cr_buf[i];

                const float r = y_final + 1.402f * cr_val;
                const float g = y_final - 0.344136f * cb_val - 0.714136f * cr_val;
                const float b = y_final + 1.772f * cb_val;

                uint8_t* p = row + x * 4;
                p[0] = optica::clamp_u8(static_cast<int>(r + 0.5f));
                p[1] = optica::clamp_u8(static_cast<int>(g + 0.5f));
                p[2] = optica::clamp_u8(static_cast<int>(b + 0.5f));
            }
        }
    });

    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

} // extern "C"
