#include "optica_core.h"

#include <algorithm>
#include <cmath>
#include <jni.h>
#include <vector>

namespace {

struct DiscTap {
    float dx;
    float dy;
};

std::vector<DiscTap> make_fibonacci_disc(int count) {
    constexpr float kGoldenAngle = 2.39996323f;
    std::vector<DiscTap> taps(count);
    for (int i = 0; i < count; ++i) {
        const float r = std::sqrt((i + 0.5f) / static_cast<float>(count));
        const float theta = i * kGoldenAngle;
        taps[i] = {r * std::cos(theta), r * std::sin(theta)};
    }
    return taps;
}

float aperture_strength(float f_stop) {
    const float clamped = std::clamp(f_stop, 1.4f, 16.0f);
    const float norm = 1.0f - (clamped - 1.4f) / 14.6f;
    return std::clamp(0.18f + 0.80f * (norm * norm * 0.55f + norm * 0.45f), 0.14f, 0.98f);
}

float aperture_to_radius(float f_stop, int width) {
    const float clamped = std::clamp(f_stop, 1.4f, 16.0f);
    const float norm = 1.0f - (clamped - 1.4f) / 14.6f;
    const float curved = norm * norm * 0.65f + norm * 0.35f;
    const float frac = 0.0022f + curved * 0.0135f;
    return std::clamp(width * frac, 2.0f, 34.0f);
}

void build_continuous_depth_falloff(
    const float* alpha,
    int w,
    int h,
    float focus_norm_y,
    std::vector<float>& out_depth
) {
    const int n = w * h;
    const float max_dist = std::max(16.0f, std::min(w, h) * 0.22f);
    std::vector<float> dist(n);
    for (int i = 0; i < n; ++i) {
        dist[i] = (alpha[i] >= 0.48f) ? 0.0f : max_dist;
    }

    for (int y = 0; y < h; ++y) {
        const int row = y * w;
        for (int x = 0; x < w; ++x) {
            const int idx = row + x;
            float d = dist[idx];
            if (d == 0.0f) continue;
            if (x > 0) d = std::min(d, dist[idx - 1] + 1.0f);
            if (y > 0) d = std::min(d, dist[idx - w] + 1.0f);
            if (x > 0 && y > 0) d = std::min(d, dist[idx - w - 1] + 1.414f);
            dist[idx] = d;
        }
    }
    for (int y = h - 1; y >= 0; --y) {
        const int row = y * w;
        for (int x = w - 1; x >= 0; --x) {
            const int idx = row + x;
            float d = dist[idx];
            if (d == 0.0f) continue;
            if (x < w - 1) d = std::min(d, dist[idx + 1] + 1.0f);
            if (y < h - 1) d = std::min(d, dist[idx + w] + 1.0f);
            if (x < w - 1 && y < h - 1) d = std::min(d, dist[idx + w + 1] + 1.414f);
            dist[idx] = d;
        }
    }

    out_depth.resize(n);
    for (int y = 0; y < h; ++y) {
        const float y_norm = static_cast<float>(y) / static_cast<float>(std::max(1, h));
        const float ground_bias = std::clamp(
            1.0f - std::clamp(y_norm - focus_norm_y, 0.0f, 0.55f) * 0.85f,
            0.42f,
            1.0f
        );
        const int row = y * w;
        for (int x = 0; x < w; ++x) {
            const float contour = optica::smoothstep(max_dist * 0.03f, max_dist * 0.90f, dist[row + x]);
            out_depth[row + x] = optica::clamp01(contour * ground_bias);
        }
    }
}

void bilinear_upscale_mask(
    const float* src,
    int sw,
    int sh,
    float* dst,
    int dw,
    int dh
) {
    const float sx_scale = static_cast<float>(std::max(1, sw - 1)) / static_cast<float>(std::max(1, dw - 1));
    const float sy_scale = static_cast<float>(std::max(1, sh - 1)) / static_cast<float>(std::max(1, dh - 1));
    optica::parallel_for(0, dh, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float my = y * sy_scale;
            const int iy0 = std::clamp(static_cast<int>(my), 0, sh - 1);
            const int iy1 = std::min(sh - 1, iy0 + 1);
            const float fy = my - iy0;
            float* out_row = dst + y * dw;
            for (int x = 0; x < dw; ++x) {
                const float mx = x * sx_scale;
                const int ix0 = std::clamp(static_cast<int>(mx), 0, sw - 1);
                const int ix1 = std::min(sw - 1, ix0 + 1);
                const float fx = mx - ix0;
                const float m00 = src[iy0 * sw + ix0];
                const float m10 = src[iy0 * sw + ix1];
                const float m01 = src[iy1 * sw + ix0];
                const float m11 = src[iy1 * sw + ix1];
                const float val = (m00 * (1.0f - fx) + m10 * fx) * (1.0f - fy) +
                                  (m01 * (1.0f - fx) + m11 * fx) * fy;
                out_row[x] = optica::clamp01(val);
            }
        }
    });
}

// Background-only HDR optical disc gather: excludes foreground pixels so subject never bleeds into background!
void render_foreground_excluded_bokeh(
    const uint8_t* rgba,
    int w,
    int h,
    int stride_bytes,
    const float* fg_alpha,
    const float* depth_map,
    float max_radius,
    float strength,
    bool highlight_bloom,
    const std::vector<DiscTap>& taps,
    uint8_t* out_rgba,
    int out_stride_bytes,
    bool overlay_mode
) {
    const int n = w * h;
    const float* srgb_lut = optica_srgb_to_linear_lut();
    const uint8_t* gamma_lut = optica_linear_to_srgb_lut();

    std::vector<float> lin_r(n), lin_g(n), lin_b(n), bg_weight(n);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = rgba + y * stride_bytes;
            const int off = y * w;
            for (int x = 0; x < w; ++x) {
                const int p = x * 4;
                float r = srgb_lut[row[p]];
                float g = srgb_lut[row[p + 1]];
                float b = srgb_lut[row[p + 2]];

                // Exclude foreground pixels from contributing color to the background bokeh disc
                const float fg = fg_alpha[off + x];
                const float bg_w = 1.0f - optica::smoothstep(0.22f, 0.72f, fg);
                bg_weight[off + x] = bg_w;

                if (highlight_bloom && bg_w > 0.35f) {
                    const float lum = r * 0.2126f + g * 0.7152f + b * 0.0722f;
                    if (lum > 0.58f) {
                        const float boost = 1.0f + (lum - 0.58f) * 2.15f;
                        r *= boost;
                        g *= boost;
                        b *= boost;
                    }
                }
                lin_r[off + x] = r;
                lin_g[off + x] = g;
                lin_b[off + x] = b;
            }
        }
    });

    // Edge-clean weighted background pre-pass suppresses coarse aliasing without bleeding foreground
    const int tap_count = static_cast<int>(taps.size());
    const int max_x = w - 1;
    const int max_y = h - 1;

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* src_row = rgba + y * stride_bytes;
            uint8_t* dst_row = out_rgba + y * out_stride_bytes;
            const int off = y * w;

            for (int x = 0; x < w; ++x) {
                const int idx = off + x;
                const float fg = fg_alpha[idx];
                const float depth = depth_map[idx];

                // Crisp foreground zone: untouched sensor sharpness (zero hazy overlap)
                const float edge_soft = optica::smoothstep(0.26f, 0.80f, fg);
                const float coc_norm = optica::clamp01((1.0f - edge_soft) * depth * strength);

                if (coc_norm <= 0.02f) {
                    if (overlay_mode) {
                        dst_row[x * 4] = 0;
                        dst_row[x * 4 + 1] = 0;
                        dst_row[x * 4 + 2] = 0;
                        dst_row[x * 4 + 3] = 0;
                    } else {
                        dst_row[x * 4] = src_row[x * 4];
                        dst_row[x * 4 + 1] = src_row[x * 4 + 1];
                        dst_row[x * 4 + 2] = src_row[x * 4 + 2];
                        dst_row[x * 4 + 3] = 255;
                    }
                    continue;
                }

                // Variable CoC radius per pixel based on real depth!
                const float local_r = std::max(1.0f, max_radius * coc_norm);
                float sum_r = 0.0f, sum_g = 0.0f, sum_b = 0.0f, sum_w = 0.0f;

                for (int t = 0; t < tap_count; ++t) {
                    const int sx = std::clamp(static_cast<int>(std::lround(x + taps[t].dx * local_r)), 0, max_x);
                    const int sy = std::clamp(static_cast<int>(std::lround(y + taps[t].dy * local_r)), 0, max_y);
                    const int sidx = sy * w + sx;
                    const float w_bg = bg_weight[sidx];
                    if (w_bg > 0.02f) {
                        // Subtle cat-eye / optical aperture apodization gives creamy center + clean orb rim
                        const float tap_w = w_bg;
                        sum_r += lin_r[sidx] * tap_w;
                        sum_g += lin_g[sidx] * tap_w;
                        sum_b += lin_b[sidx] * tap_w;
                        sum_w += tap_w;
                    }
                }

                uint8_t br, bg_c, bb;
                if (sum_w > 0.08f) {
                    const float inv = 1.0f / sum_w;
                    const float ar = optica::clamp01(sum_r * inv);
                    const float ag = optica::clamp01(sum_g * inv);
                    const float ab = optica::clamp01(sum_b * inv);
                    br = gamma_lut[std::clamp(static_cast<int>(ar * 4096.0f), 0, 4096)];
                    bg_c = gamma_lut[std::clamp(static_cast<int>(ag * 4096.0f), 0, 4096)];
                    bb = gamma_lut[std::clamp(static_cast<int>(ab * 4096.0f), 0, 4096)];
                } else {
                    br = src_row[x * 4];
                    bg_c = src_row[x * 4 + 1];
                    bb = src_row[x * 4 + 2];
                }

                if (overlay_mode) {
                    const float blend = optica::clamp01((1.0f - edge_soft) * depth * strength);
                    dst_row[x * 4] = br;
                    dst_row[x * 4 + 1] = bg_c;
                    dst_row[x * 4 + 2] = bb;
                    dst_row[x * 4 + 3] = optica::clamp_u8(static_cast<int>(std::lround(blend * 245.0f)));
                } else {
                    // Tight clean blend only right at fine hair/shoulder boundary
                    const float blend = optica::clamp01(1.0f - edge_soft);
                    const int sr = src_row[x * 4];
                    const int sg = src_row[x * 4 + 1];
                    const int sb = src_row[x * 4 + 2];
                    dst_row[x * 4] = optica::clamp_u8(static_cast<int>(std::lround(sr + (br - sr) * blend)));
                    dst_row[x * 4 + 1] = optica::clamp_u8(static_cast<int>(std::lround(sg + (bg_c - sg) * blend)));
                    dst_row[x * 4 + 2] = optica::clamp_u8(static_cast<int>(std::lround(sb + (bb - sb) * blend)));
                    dst_row[x * 4 + 3] = 255;
                }
            }
        }
    });
}

} // namespace

extern "C" {

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeRenderOpticalPortrait(
    JNIEnv* env,
    jobject,
    jobject src_bitmap,
    jobject dst_bitmap,
    jfloatArray mask_array,
    jint mask_w,
    jint mask_h,
    jfloat aperture_fstop,
    jfloat /*focus_norm_x*/,
    jfloat focus_norm_y,
    jboolean live_overlay_mode,
    jfloat focus_gain
) {
    if (!src_bitmap || !dst_bitmap || !mask_array || mask_w <= 0 || mask_h <= 0) return JNI_FALSE;

    AndroidBitmapInfo src_info{}, dst_info{};
    if (AndroidBitmap_getInfo(env, src_bitmap, &src_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, dst_bitmap, &dst_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (src_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || dst_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }
    if (src_info.width != dst_info.width || src_info.height != dst_info.height) return JNI_FALSE;

    const int w = static_cast<int>(src_info.width);
    const int h = static_cast<int>(src_info.height);
    const int n = w * h;

    void* src_pix = nullptr;
    void* dst_pix = nullptr;
    if (AndroidBitmap_lockPixels(env, src_bitmap, &src_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !src_pix) {
        return JNI_FALSE;
    }
    if (AndroidBitmap_lockPixels(env, dst_bitmap, &dst_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !dst_pix) {
        AndroidBitmap_unlockPixels(env, src_bitmap);
        return JNI_FALSE;
    }

    jfloat* mask_ptr = env->GetFloatArrayElements(mask_array, nullptr);
    if (!mask_ptr) {
        AndroidBitmap_unlockPixels(env, dst_bitmap);
        AndroidBitmap_unlockPixels(env, src_bitmap);
        return JNI_FALSE;
    }

    const uint8_t* s_bytes = static_cast<const uint8_t*>(src_pix);
    std::vector<float> guide(n), coarse(n), refined(n);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = s_bytes + y * src_info.stride;
            float* g_row = guide.data() + y * w;
            for (int x = 0; x < w; ++x) {
                const int p = x * 4;
                g_row[x] = (77.0f * row[p] + 150.0f * row[p + 1] + 29.0f * row[p + 2]) / (256.0f * 255.0f);
            }
        }
    });

    bilinear_upscale_mask(mask_ptr, mask_w, mask_h, coarse.data(), w, h);
    env->ReleaseFloatArrayElements(mask_array, mask_ptr, JNI_ABORT);

    const int guide_r = std::clamp(std::min(w, h) / 48, 4, 14);
    optica_guided_filter(guide.data(), coarse.data(), refined.data(), w, h, guide_r, 0.0018f);

    std::vector<float> depth_map;
    build_continuous_depth_falloff(refined.data(), w, h, focus_norm_y, depth_map);

    const bool is_live = (live_overlay_mode == JNI_TRUE);
    const float gain = is_live ? std::clamp(focus_gain, 0.2f, 1.0f) : 1.0f;
    const float base_r = aperture_to_radius(aperture_fstop, w) * (is_live ? (0.52f + 0.30f * gain) : 1.0f);
    const float strength = aperture_strength(aperture_fstop) * (is_live ? (0.72f * gain) : 1.0f);

    static const auto kLiveTaps = make_fibonacci_disc(20);
    static const auto kStillTaps = make_fibonacci_disc(44);

    render_foreground_excluded_bokeh(
        s_bytes,
        w,
        h,
        static_cast<int>(src_info.stride),
        refined.data(),
        depth_map.data(),
        base_r,
        strength,
        aperture_fstop <= 4.2f,
        is_live ? kLiveTaps : kStillTaps,
        static_cast<uint8_t*>(dst_pix),
        static_cast<int>(dst_info.stride),
        is_live
    );

    AndroidBitmap_unlockPixels(env, dst_bitmap);
    AndroidBitmap_unlockPixels(env, src_bitmap);
    return JNI_TRUE;
}

} // extern "C"
