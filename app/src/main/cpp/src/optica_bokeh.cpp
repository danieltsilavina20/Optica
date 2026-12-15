#include "optica_core.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <memory>
#include <mutex>
#include <unordered_map>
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
    return std::clamp(0.22f + 0.78f * (norm * norm * 0.52f + norm * 0.48f), 0.16f, 0.99f);
}

float aperture_to_radius(float f_stop, int width) {
    const float clamped = std::clamp(f_stop, 1.4f, 16.0f);
    const float norm = 1.0f - (clamped - 1.4f) / 14.6f;
    const float curved = norm * norm * 0.62f + norm * 0.38f;
    const float frac = 0.0026f + curved * 0.0175f;
    return std::clamp(width * frac, 2.5f, 44.0f);
}

// Color + luma joint-bilateral contour polish inside transition band [0.10, 0.90]:
// snaps hair/skin/clothing edges cleanly onto RGB boundaries and erases background spill.
void refine_alpha_contours_rgb(
    const uint8_t* rgba,
    int aw,
    int ah,
    int stride_bytes,
    const float* in_alpha,
    float* out_alpha,
    int w,
    int h,
    int radius
) {
    const int n = w * h;
    std::copy(in_alpha, in_alpha + n, out_alpha);
    if (w < 16 || h < 16 || aw < 16 || ah < 16) return;

    // Precompute spatial weights for (2r+1)x(2r+1) with step 1 (r<=3)
    const int r = std::clamp(radius, 2, 3);
    constexpr float inv_color_var = 1.0f / (2.0f * 24.0f * 24.0f);
    constexpr float inv_spatial_var = 1.0f / (2.0f * 2.2f * 2.2f);

    optica::parallel_for(r, h - r, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int sy = std::clamp((y * ah) / h, 0, ah - 1);
            const uint8_t* srow = rgba + static_cast<size_t>(sy) * stride_bytes;
            const int row_off = y * w;

            for (int x = r; x < w - r; ++x) {
                const int idx = row_off + x;
                const float ca = in_alpha[idx];
                // Only refine transition halo pixels; preserve solid core & clean sky
                if (ca <= 0.08f || ca >= 0.92f) {
                    out_alpha[idx] = (ca >= 0.92f) ? 1.0f : (ca <= 0.08f ? 0.0f : ca);
                    continue;
                }

                const int sx = std::clamp((x * aw) / w, 0, aw - 1);
                const int cp = sx * 4;
                const int cr = srow[cp];
                const int cg = srow[cp + 1];
                const int cb = srow[cp + 2];

                float sum_a = ca * 1.25f;
                float sum_w = 1.25f;

                for (int ky = -r; ky <= r; ++ky) {
                    const int ny = y + ky;
                    const int nsy = std::clamp((ny * ah) / h, 0, ah - 1);
                    const uint8_t* nrow = rgba + static_cast<size_t>(nsy) * stride_bytes;
                    const int nrow_off = ny * w;
                    for (int kx = -r; kx <= r; ++kx) {
                        if (kx == 0 && ky == 0) continue;
                        const int nx = x + kx;
                        const int nsx = std::clamp((nx * aw) / w, 0, aw - 1);
                        const int np = nsx * 4;
                        const int dr = nrow[np] - cr;
                        const int dg = nrow[np + 1] - cg;
                        const int db = nrow[np + 2] - cb;
                        const float color_d2 = static_cast<float>(dr * dr + dg * dg + db * db) * 0.333f;
                        const float spat_d2 = static_cast<float>(kx * kx + ky * ky);
                        const float w_k = std::exp(-color_d2 * inv_color_var - spat_d2 * inv_spatial_var);
                        sum_a += in_alpha[nrow_off + nx] * w_k;
                        sum_w += w_k;
                    }
                }

                const float smoothed = sum_a / std::max(0.001f, sum_w);
                out_alpha[idx] = optica::smoothstep(0.14f, 0.86f, smoothed);
            }
        }
    });
}

void build_continuous_depth_falloff(
    const float* alpha,
    int w,
    int h,
    float focus_norm_y,
    std::vector<float>& out_depth
) {
    const int n = w * h;
    const float max_dist = std::max(14.0f, std::min(w, h) * 0.20f);
    std::vector<float> dist(n);
    for (int i = 0; i < n; ++i) {
        const float a = alpha[i];
        // Continuous seed instead of hard binary cliff -> eliminates stair-step rings
        if (a >= 0.74f) {
            dist[i] = 0.0f;
        } else if (a > 0.16f) {
            dist[i] = ((0.74f - a) / 0.58f) * (max_dist * 0.09f);
        } else {
            dist[i] = max_dist;
        }
    }

    for (int y = 0; y < h; ++y) {
        const int row = y * w;
        for (int x = 0; x < w; ++x) {
            const int idx = row + x;
            float d = dist[idx];
            if (d <= 0.0f) continue;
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
            if (d <= 0.0f) continue;
            if (x < w - 1) d = std::min(d, dist[idx + 1] + 1.0f);
            if (y < h - 1) d = std::min(d, dist[idx + w] + 1.0f);
            if (x < w - 1 && y < h - 1) d = std::min(d, dist[idx + w + 1] + 1.414f);
            dist[idx] = d;
        }
    }

    std::vector<float> raw_depth(n);
    for (int y = 0; y < h; ++y) {
        const float y_norm = static_cast<float>(y) / static_cast<float>(std::max(1, h));
        const float ground_bias = std::clamp(
            1.0f - std::clamp(y_norm - focus_norm_y, 0.0f, 0.55f) * 0.78f,
            0.48f,
            1.0f
        );
        const int row = y * w;
        for (int x = 0; x < w; ++x) {
            const float contour = optica::smoothstep(max_dist * 0.015f, max_dist * 0.82f, dist[row + x]);
            raw_depth[row + x] = optica::clamp01(contour * ground_bias);
        }
    }

    out_depth.resize(n);
    std::vector<float> tmp(n);
    const int smooth_r = std::clamp(std::min(w, h) / 64, 2, 6);
    optica_box_mean(raw_depth.data(), tmp.data(), out_depth.data(), w, h, smooth_r);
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

// Background-only HDR optical disc gather: excludes foreground pixels so subject never bleeds into background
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

                const float fg = fg_alpha[off + x];
                const float bg_w = 1.0f - optica::smoothstep(0.14f, 0.62f, fg);
                bg_weight[off + x] = bg_w;

                if (highlight_bloom && bg_w > 0.24f) {
                    const float lum = r * 0.2126f + g * 0.7152f + b * 0.0722f;
                    if (lum > 0.42f) {
                        const float boost = 1.0f + (lum - 0.42f) * 3.15f;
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

    const int tap_count = static_cast<int>(taps.size());
    const int max_x = w - 1;
    const int max_y = h - 1;
    const float inv_half_w = 2.0f / static_cast<float>(std::max(1, w));
    const float inv_half_h = 2.0f / static_cast<float>(std::max(1, h));

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* src_row = rgba + y * stride_bytes;
            uint8_t* dst_row = out_rgba + y * out_stride_bytes;
            const int off = y * w;
            const float cy_norm = y * inv_half_h - 1.0f;

            for (int x = 0; x < w; ++x) {
                const int idx = off + x;
                const float fg = fg_alpha[idx];
                const float depth = depth_map[idx];

                const float edge_soft = optica::smoothstep(0.18f, 0.74f, fg);
                const float coc_norm = optica::clamp01((1.0f - edge_soft) * depth * strength);

                if (coc_norm <= 0.015f) {
                    if (overlay_mode) {
                        dst_row[x * 4] = 0;
                        dst_row[x * 4 + 1] = 0;
                        dst_row[x * 4 + 2] = 0;
                        dst_row[x * 4 + 3] = 0;
                    } else if (fg >= 0.84f && x > 0 && x < max_x && y > 0 && y < max_y) {
                        // Subtle micro-clarity on focused subject (eyes/skin/hair) so subject pops naturally
                        const uint8_t* row_u = rgba + (y - 1) * stride_bytes;
                        const uint8_t* row_d = rgba + (y + 1) * stride_bytes;
                        const int p4 = x * 4;
                        const int sr = src_row[p4];
                        const int sg = src_row[p4 + 1];
                        const int sb = src_row[p4 + 2];
                        const int avg_l = (
                            (src_row[p4 - 4] + 2 * src_row[p4 - 3] + src_row[p4 - 2]) +
                            (src_row[p4 + 4] + 2 * src_row[p4 + 5] + src_row[p4 + 6]) +
                            (row_u[p4] + 2 * row_u[p4 + 1] + row_u[p4 + 2]) +
                            (row_d[p4] + 2 * row_d[p4 + 1] + row_d[p4 + 2])
                        ) >> 4;
                        const int cur_l = (sr + 2 * sg + sb) >> 2;
                        const int hf = cur_l - avg_l;
                        const int delta = (std::abs(hf) > 3)
                            ? std::clamp(static_cast<int>(std::lround(hf * 0.14f)), -10, 10)
                            : 0;
                        dst_row[p4] = optica::clamp_u8(sr + delta);
                        dst_row[p4 + 1] = optica::clamp_u8(sg + delta);
                        dst_row[p4 + 2] = optica::clamp_u8(sb + delta);
                        dst_row[p4 + 3] = 255;
                    } else {
                        dst_row[x * 4] = src_row[x * 4];
                        dst_row[x * 4 + 1] = src_row[x * 4 + 1];
                        dst_row[x * 4 + 2] = src_row[x * 4 + 2];
                        dst_row[x * 4 + 3] = 255;
                    }
                    continue;
                }

                // Optical cat's-eye corner aperture shaping (authentic prime lens mechanical vignetting)
                const float cx_norm = x * inv_half_w - 1.0f;
                const float r_center = std::sqrt(cx_norm * cx_norm + cy_norm * cy_norm);
                const float cats_eye = std::clamp(r_center * 0.24f, 0.0f, 0.26f);
                const float dir_x = (r_center > 0.02f) ? (cx_norm / r_center) : 0.0f;
                const float dir_y = (r_center > 0.02f) ? (cy_norm / r_center) : 0.0f;

                const float local_r = std::max(1.0f, max_radius * coc_norm);
                float sum_r = 0.0f, sum_g = 0.0f, sum_b = 0.0f, sum_w = 0.0f;

                for (int t = 0; t < tap_count; ++t) {
                    const float tx = taps[t].dx;
                    const float ty = taps[t].dy;
                    const float radial_proj = tx * dir_x + ty * dir_y;
                    const float ox = tx - dir_x * (radial_proj * cats_eye);
                    const float oy = ty - dir_y * (radial_proj * cats_eye);

                    const int sx = std::clamp(static_cast<int>(std::lround(x + ox * local_r)), 0, max_x);
                    const int sy = std::clamp(static_cast<int>(std::lround(y + oy * local_r)), 0, max_y);
                    const int sidx = sy * w + sx;
                    const float w_bg = bg_weight[sidx];
                    if (w_bg > 0.02f) {
                        // Fast prime lens CoC profile: flat disc with slight crisp optical outer ring
                        const float r2 = tx * tx + ty * ty;
                        const float ap_w = w_bg * (0.94f + 0.12f * r2);
                        sum_r += lin_r[sidx] * ap_w;
                        sum_g += lin_g[sidx] * ap_w;
                        sum_b += lin_b[sidx] * ap_w;
                        sum_w += ap_w;
                    }
                }

                // Concave gap fallback (neck/collar/hair gaps): try tight inner disc before falling back
                if (sum_w <= 0.14f && local_r > 2.4f) {
                    const float inner_r = local_r * 0.36f;
                    for (int t = 0; t < tap_count; ++t) {
                        const int sx = std::clamp(static_cast<int>(std::lround(x + taps[t].dx * inner_r)), 0, max_x);
                        const int sy = std::clamp(static_cast<int>(std::lround(y + taps[t].dy * inner_r)), 0, max_y);
                        const int sidx = sy * w + sx;
                        const float w_bg = bg_weight[sidx];
                        if (w_bg > 0.02f) {
                            sum_r += lin_r[sidx] * w_bg;
                            sum_g += lin_g[sidx] * w_bg;
                            sum_b += lin_b[sidx] * w_bg;
                            sum_w += w_bg;
                        }
                    }
                }

                uint8_t br, bg_c, bb;
                if (sum_w > 0.06f) {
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
                    const float a_f = blend * 0.96f;
                    dst_row[x * 4] = optica::clamp_u8(static_cast<int>(std::lround(br * a_f)));
                    dst_row[x * 4 + 1] = optica::clamp_u8(static_cast<int>(std::lround(bg_c * a_f)));
                    dst_row[x * 4 + 2] = optica::clamp_u8(static_cast<int>(std::lround(bb * a_f)));
                    dst_row[x * 4 + 3] = optica::clamp_u8(static_cast<int>(std::lround(a_f * 255.0f)));
                } else {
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

struct BokehLiveSession {
    int width = 0;
    int height = 0;
    std::vector<float> prev_alpha;
    std::vector<float> prev_luma;
    float presence_fade = 0.0f;
    int missing_frames = 0;
    int confirm_streak = 0;
};

std::mutex g_bokeh_mutex;
jlong g_next_bokeh_id = 1;
std::unordered_map<jlong, std::unique_ptr<BokehLiveSession>> g_bokeh_sessions;

inline void yuv_to_rgba_pixel(int y_val, int u_val, int v_val, uint8_t* dst) {
    const int y = std::max(0, y_val - 16);
    const int u = u_val - 128;
    const int v = v_val - 128;
    const int c298 = 298 * y + 128;
    const int r = (c298 + 409 * v) >> 8;
    const int g = (c298 - 100 * u - 208 * v) >> 8;
    const int b = (c298 + 516 * u) >> 8;
    dst[0] = optica::clamp_u8(r);
    dst[1] = optica::clamp_u8(g);
    dst[2] = optica::clamp_u8(b);
    dst[3] = 255;
}

} // namespace

extern "C" {

OPTICA_EXPORT JNIEXPORT jlong JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeCreateBokehSession(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_bokeh_mutex);
    const jlong id = g_next_bokeh_id++;
    g_bokeh_sessions[id] = std::make_unique<BokehLiveSession>();
    return id;
}

OPTICA_EXPORT JNIEXPORT void JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeReleaseBokehSession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    std::lock_guard<std::mutex> lock(g_bokeh_mutex);
    g_bokeh_sessions.erase(handle);
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeConvertYuvToAnalysisBitmap(
    JNIEnv* env,
    jobject,
    jobject y_buf,
    jobject u_buf,
    jobject v_buf,
    jint y_row_stride,
    jint uv_row_stride,
    jint uv_pixel_stride,
    jint src_w,
    jint src_h,
    jint rotation_degrees,
    jboolean mirror_horizontally,
    jobject dst_bitmap
) {
    if (!y_buf || !u_buf || !v_buf || !dst_bitmap || src_w <= 0 || src_h <= 0) return JNI_FALSE;

    const auto* y_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(y_buf));
    const auto* u_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(u_buf));
    const auto* v_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(v_buf));
    if (!y_ptr || !u_ptr || !v_ptr) return JNI_FALSE;

    const jlong y_cap = env->GetDirectBufferCapacity(y_buf);
    const jlong u_cap = env->GetDirectBufferCapacity(u_buf);
    const jlong v_cap = env->GetDirectBufferCapacity(v_buf);
    if (y_cap <= 0 || u_cap <= 0 || v_cap <= 0) return JNI_FALSE;

    AndroidBitmapInfo dst_info{};
    if (AndroidBitmap_getInfo(env, dst_bitmap, &dst_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (dst_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    void* dst_pix = nullptr;
    if (AndroidBitmap_lockPixels(env, dst_bitmap, &dst_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !dst_pix) {
        return JNI_FALSE;
    }

    const int dw = static_cast<int>(dst_info.width);
    const int dh = static_cast<int>(dst_info.height);
    const int rot = ((rotation_degrees % 360) + 360) % 360;
    const bool mirror = (mirror_horizontally == JNI_TRUE);
    const int uv_h = src_h / 2;
    const int uv_w = src_w / 2;
    uint8_t* dst_base = static_cast<uint8_t*>(dst_pix);

    optica::parallel_for(0, dh, [&](int dy0, int dy1) {
        for (int dy = dy0; dy < dy1; ++dy) {
            uint8_t* drow = dst_base + static_cast<size_t>(dy) * dst_info.stride;
            const float ny = (dy + 0.5f) / static_cast<float>(dh);
            for (int dx = 0; dx < dw; ++dx) {
                float nx = (dx + 0.5f) / static_cast<float>(dw);
                if (mirror) nx = 1.0f - nx;

                float snx = nx, sny = ny;
                if (rot == 90) {
                    snx = ny;
                    sny = 1.0f - nx;
                } else if (rot == 180) {
                    snx = 1.0f - nx;
                    sny = 1.0f - ny;
                } else if (rot == 270) {
                    snx = 1.0f - ny;
                    sny = nx;
                }

                const int sx = std::clamp(static_cast<int>(snx * src_w), 0, src_w - 1);
                const int sy = std::clamp(static_cast<int>(sny * src_h), 0, src_h - 1);
                const jlong y_idx = static_cast<jlong>(sy) * y_row_stride + sx;
                const int uvx = std::clamp(sx / 2, 0, uv_w - 1);
                const int uvy = std::clamp(sy / 2, 0, uv_h - 1);
                const jlong uv_idx = static_cast<jlong>(uvy) * uv_row_stride + static_cast<jlong>(uvx) * uv_pixel_stride;

                const int yv = (y_idx >= 0 && y_idx < y_cap) ? y_ptr[y_idx] : 16;
                const int uv_u = (uv_idx >= 0 && uv_idx < u_cap) ? u_ptr[uv_idx] : 128;
                const int uv_v = (uv_idx >= 0 && uv_idx < v_cap) ? v_ptr[uv_idx] : 128;
                yuv_to_rgba_pixel(yv, uv_u, uv_v, drow + dx * 4);
            }
        }
    });

    AndroidBitmap_unlockPixels(env, dst_bitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jfloat JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeComputePortraitLiveMask(
    JNIEnv* env,
    jobject,
    jlong session_handle,
    jobject analysis_bitmap,
    jfloatArray raw_mask_array,
    jint mask_w,
    jint mask_h,
    jfloat focus_norm_y,
    jint out_w,
    jint out_h,
    jbyteArray out_rgba_mask
) {
    if (!analysis_bitmap || !raw_mask_array || !out_rgba_mask || mask_w <= 0 || mask_h <= 0 || out_w <= 0 || out_h <= 0) {
        return 0.0f;
    }

    const int n = out_w * out_h;
    if (env->GetArrayLength(out_rgba_mask) < n * 4) return 0.0f;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, analysis_bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return 0.0f;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return 0.0f;

    const int raw_len = env->GetArrayLength(raw_mask_array);
    if (raw_len < mask_w * mask_h) return 0.0f;

    jfloat* raw_ptr = env->GetFloatArrayElements(raw_mask_array, nullptr);
    if (!raw_ptr) return 0.0f;

    // Step 1: Validate coherent human subject (allows smaller/farther people while rejecting uncertain object blobs)
    int fg_hits = 0;
    int strong_core = 0;
    const int total_raw = mask_w * mask_h;
    for (int i = 0; i < total_raw; ++i) {
        const float v = raw_ptr[i];
        if (v >= 0.54f) ++fg_hits;
        if (v >= 0.86f) ++strong_core;
    }
    const float coverage = static_cast<float>(fg_hits) / static_cast<float>(std::max(1, total_raw));
    const float core_ratio = static_cast<float>(strong_core) / static_cast<float>(std::max(1, total_raw));
    const float core_purity = static_cast<float>(strong_core) / static_cast<float>(std::max(1, fg_hits));
    const bool valid_target = (coverage >= 0.045f && coverage <= 0.84f &&
                               core_ratio >= 0.026f && core_purity >= 0.36f);

    bool should_render_human = false;
    {
        std::lock_guard<std::mutex> lock(g_bokeh_mutex);
        auto it = g_bokeh_sessions.find(session_handle);
        if (it != g_bokeh_sessions.end()) {
            BokehLiveSession& sess = *it->second;
            if (!valid_target) {
                sess.confirm_streak = std::max(0, sess.confirm_streak - 1);
                sess.missing_frames++;
                sess.presence_fade = std::max(0.0f, sess.presence_fade - 0.14f);
                if (sess.missing_frames >= 5) {
                    sess.prev_alpha.clear();
                    sess.confirm_streak = 0;
                }
                if (sess.presence_fade <= 0.01f) {
                    env->ReleaseFloatArrayElements(raw_mask_array, raw_ptr, JNI_ABORT);
                    return 0.0f;
                }
            } else {
                sess.missing_frames = 0;
                sess.confirm_streak = std::min(12, sess.confirm_streak + 1);
                if (sess.confirm_streak >= 2) {
                    sess.presence_fade = std::min(1.0f, sess.presence_fade + 0.18f);
                }
                should_render_human = (sess.confirm_streak >= 2 || sess.presence_fade > 0.01f);
            }
        } else {
            should_render_human = valid_target;
        }
    }

    if (!valid_target || !should_render_human) {
        env->ReleaseFloatArrayElements(raw_mask_array, raw_ptr, JNI_ABORT);
        std::lock_guard<std::mutex> lock(g_bokeh_mutex);
        auto it = g_bokeh_sessions.find(session_handle);
        return (it != g_bokeh_sessions.end()) ? it->second->presence_fade : 0.0f;
    }

    std::vector<float> coarse(n);
    bilinear_upscale_mask(raw_ptr, mask_w, mask_h, coarse.data(), out_w, out_h);
    env->ReleaseFloatArrayElements(raw_mask_array, raw_ptr, JNI_ABORT);

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, analysis_bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return 0.0f;
    }

    const int aw = static_cast<int>(info.width);
    const int ah = static_cast<int>(info.height);
    const uint8_t* src_base = static_cast<const uint8_t*>(pixels);

    std::vector<float> guide(n);
    optica::parallel_for(0, out_h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int sy = std::clamp((y * ah) / out_h, 0, ah - 1);
            const uint8_t* row = src_base + static_cast<size_t>(sy) * info.stride;
            float* grow = guide.data() + y * out_w;
            for (int x = 0; x < out_w; ++x) {
                const int sx = std::clamp((x * aw) / out_w, 0, aw - 1);
                const int p = sx * 4;
                grow[x] = (77.0f * row[p] + 150.0f * row[p + 1] + 29.0f * row[p + 2]) / (256.0f * 255.0f);
            }
        }
    });

    // Step 2: Guided luma snapping + joint RGB contour refinement (removes hair/shoulder halos)
    std::vector<float> guided(n), refined(n);
    const int guide_r = std::clamp(std::min(out_w, out_h) / 30, 5, 12);
    optica_guided_filter(guide.data(), coarse.data(), guided.data(), out_w, out_h, guide_r, 0.0010f);
    refine_alpha_contours_rgb(src_base, aw, ah, static_cast<int>(info.stride), guided.data(), refined.data(), out_w, out_h, 3);
    AndroidBitmap_unlockPixels(env, analysis_bitmap);

    // Step 3: Motion-adaptive temporal anti-jitter
    float presence = 1.0f;
    {
        std::lock_guard<std::mutex> lock(g_bokeh_mutex);
        auto it = g_bokeh_sessions.find(session_handle);
        if (it != g_bokeh_sessions.end()) {
            BokehLiveSession& sess = *it->second;
            presence = sess.presence_fade;

            if (sess.width == out_w && sess.height == out_h &&
                sess.prev_alpha.size() == static_cast<size_t>(n) &&
                sess.prev_luma.size() == static_cast<size_t>(n)
            ) {
                optica::parallel_for(0, n, [&](int i0, int i1) {
                    for (int i = i0; i < i1; ++i) {
                        const float dl = std::abs(guide[i] - sess.prev_luma[i]) * 255.0f;
                        const float da = std::abs(refined[i] - sess.prev_alpha[i]);
                        const float motion = std::clamp((dl - 5.5f) / 13.0f, 0.0f, 1.0f);
                        const float mask_jump = std::clamp((da - 0.16f) / 0.34f, 0.0f, 1.0f);
                        const float update_w = std::clamp(0.22f + 0.72f * std::max(motion, mask_jump), 0.22f, 0.94f);
                        const float stabilized = sess.prev_alpha[i] * (1.0f - update_w) + refined[i] * update_w;
                        refined[i] = optica::clamp01(stabilized);
                    }
                });
            }
            sess.width = out_w;
            sess.height = out_h;
            sess.prev_alpha = refined;
            sess.prev_luma = std::move(guide);
        }
    }

    // Step 4: Continuous optical depth falloff -> packed RG(BA) mask texture
    std::vector<float> depth_map;
    build_continuous_depth_falloff(refined.data(), out_w, out_h, focus_norm_y, depth_map);

    std::vector<uint8_t> packed(static_cast<size_t>(n) * 4);
    for (int i = 0; i < n; ++i) {
        const int p = i * 4;
        packed[p] = optica::clamp_u8(static_cast<int>(std::lround(refined[i] * 255.0f)));
        packed[p + 1] = optica::clamp_u8(static_cast<int>(std::lround(depth_map[i] * 255.0f)));
        packed[p + 2] = 0;
        packed[p + 3] = 255;
    }

    env->SetByteArrayRegion(
        out_rgba_mask,
        0,
        n * 4,
        reinterpret_cast<const jbyte*>(packed.data())
    );
    return presence;
}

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
    std::vector<float> guide(n), coarse(n), guided(n), refined(n);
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
    optica_guided_filter(guide.data(), coarse.data(), guided.data(), w, h, guide_r, 0.0010f);
    refine_alpha_contours_rgb(s_bytes, w, h, static_cast<int>(src_info.stride), guided.data(), refined.data(), w, h, 3);

    std::vector<float> depth_map;
    build_continuous_depth_falloff(refined.data(), w, h, focus_norm_y, depth_map);

    const bool is_live = (live_overlay_mode == JNI_TRUE);
    const float dof_gain = is_live
        ? std::clamp(focus_gain, 0.25f, 1.22f)
        : std::clamp(focus_gain, 0.72f, 1.30f);
    const float base_r = std::clamp(
        aperture_to_radius(aperture_fstop, w) * (is_live ? (0.55f + 0.35f * dof_gain) : dof_gain),
        2.5f,
        50.0f
    );
    const float strength = std::clamp(
        aperture_strength(aperture_fstop) * (is_live ? (0.78f * dof_gain) : (0.94f + 0.12f * (dof_gain - 1.0f))),
        0.15f,
        1.0f
    );

    static const auto kLiveTaps = make_fibonacci_disc(24);
    static const auto kStillTaps = make_fibonacci_disc(72);

    render_foreground_excluded_bokeh(
        s_bytes,
        w,
        h,
        static_cast<int>(src_info.stride),
        refined.data(),
        depth_map.data(),
        base_r,
        strength,
        aperture_fstop <= 4.8f,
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
