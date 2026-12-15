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

struct HdrFrame {
    int width = 0;
    int height = 0;
    float ev_offset = 0.0f;
    std::vector<uint8_t> rgba;
    std::vector<float> luma;
};

struct HdrSession {
    std::vector<HdrFrame> frames;
};

std::mutex g_hdr_mutex;
jlong g_next_hdr_id = 1;
std::unordered_map<jlong, std::unique_ptr<HdrSession>> g_hdr_sessions;

struct HdrTileVec {
    int dx = 0;
    int dy = 0;
};

inline uint8_t linear_to_srgb_u8(const uint8_t* lut, float lin) {
    const int idx = std::clamp(static_cast<int>(std::lround(lin * 4095.0f)), 0, 4095);
    return lut[idx];
}

float hdr_mean_mid_luma(const HdrFrame& f) {
    double s = 0.0;
    int c = 0;
    for (size_t i = 0; i < f.luma.size(); i += 8) {
        s += f.luma[i];
        ++c;
    }
    return static_cast<float>(s / std::max(1, c));
}

float hdr_empirical_gain(const HdrFrame& ref, const HdrFrame& alt, float ev_offset) {
    double sum_r = 0.0;
    double sum_a = 0.0;
    int cnt = 0;
    for (size_t i = 0; i < ref.luma.size(); i += 12) {
        const float rl = ref.luma[i];
        const float al = alt.luma[i];
        if (rl >= 24.0f && rl <= 218.0f && al >= 16.0f && al <= 230.0f) {
            sum_r += rl;
            sum_a += al;
            ++cnt;
        }
    }
    if (cnt >= 64 && sum_a > 1.0) {
        return std::clamp(static_cast<float>(sum_r / sum_a), 0.22f, 4.5f);
    }
    if (std::abs(ev_offset) > 0.05f) {
        return std::clamp(std::pow(2.0f, -ev_offset), 0.22f, 4.5f);
    }
    return std::clamp(hdr_mean_mid_luma(ref) / std::max(6.0f, hdr_mean_mid_luma(alt)), 0.22f, 4.5f);
}

void hdr_estimate_coarse_translation(
    const HdrFrame& ref,
    const HdrFrame& alt,
    int& out_dx,
    int& out_dy
) {
    const int w = ref.width;
    const int h = ref.height;
    const int step = std::max(1, w / 180);
    const int cw = std::max(16, w / step);
    const int ch = std::max(16, h / step);

    std::vector<float> rc(static_cast<size_t>(cw) * ch);
    std::vector<float> ac(static_cast<size_t>(cw) * ch);
    float rmean = 0.0f;
    float amean = 0.0f;
    for (int cy = 0; cy < ch; ++cy) {
        const int sy = std::min(h - 1, cy * step);
        for (int cx = 0; cx < cw; ++cx) {
            const int sx = std::min(w - 1, cx * step);
            const float rv = ref.luma[sy * w + sx];
            const float av = alt.luma[sy * w + sx];
            rc[cy * cw + cx] = rv;
            ac[cy * cw + cx] = av;
            rmean += rv;
            amean += av;
        }
    }
    const float inv_n = 1.0f / static_cast<float>(cw * ch);
    rmean *= inv_n;
    amean *= inv_n;
    const float norm_scale = std::clamp(rmean / std::max(6.0f, amean), 0.25f, 4.0f);
    for (int i = 0; i < cw * ch; ++i) {
        rc[i] -= rmean;
        ac[i] = (ac[i] - amean) * norm_scale;
    }

    const int max_s = std::clamp(48 / step, 3, 12);
    const int mx = std::max(max_s + 2, cw / 6);
    const int my = std::max(max_s + 2, ch / 6);
    int best_cx = 0;
    int best_cy = 0;
    double best_sad = 1e18;

    for (int dy = -max_s; dy <= max_s; ++dy) {
        for (int dx = -max_s; dx <= max_s; ++dx) {
            double sad = 0.0;
            int cnt = 0;
            for (int cy = my; cy < ch - my; ++cy) {
                for (int cx = mx; cx < cw - mx; ++cx) {
                    sad += std::abs(ac[(cy + dy) * cw + (cx + dx)] - rc[cy * cw + cx]);
                    ++cnt;
                }
            }
            const double avg = sad / std::max(1, cnt);
            if (avg < best_sad) {
                best_sad = avg;
                best_cx = dx;
                best_cy = dy;
            }
        }
    }
    out_dx = best_cx * step;
    out_dy = best_cy * step;
}

void hdr_align_local_tiles(
    const HdrFrame& ref,
    const HdrFrame& alt,
    int base_dx,
    int base_dy,
    float gain_ratio,
    int tile_size,
    int grid_w,
    int grid_h,
    std::vector<HdrTileVec>& grid
) {
    grid.resize(static_cast<size_t>(grid_w) * grid_h);
    const int w = ref.width;
    const int h = ref.height;
    constexpr int r = 4;

    optica::parallel_for(0, grid_h, [&](int gy0, int gy1) {
        for (int gy = gy0; gy < gy1; ++gy) {
            const int ys = gy * tile_size;
            const int ye = std::min(h, ys + tile_size);
            for (int gx = 0; gx < grid_w; ++gx) {
                const int xs = gx * tile_size;
                const int xe = std::min(w, xs + tile_size);
                int bdx = base_dx;
                int bdy = base_dy;
                double best_sad = 1e18;

                for (int oy = -r; oy <= r; ++oy) {
                    for (int ox = -r; ox <= r; ++ox) {
                        const int dx = base_dx + ox;
                        const int dy = base_dy + oy;
                        double sad = 0.0;
                        int cnt = 0;
                        for (int y = ys; y < ye; y += 2) {
                            const int sy = y + dy;
                            if (sy < 0 || sy >= h) continue;
                            for (int x = xs; x < xe; x += 2) {
                                const int sx = x + dx;
                                if (sx < 0 || sx >= w) continue;
                                const float rl = ref.luma[y * w + x];
                                const float al = alt.luma[sy * w + sx];
                                // Skip clipped pixels from SAD match so bracketed alignments lock on midtones
                                if (rl > 244.0f || al > 246.0f) continue;
                                sad += std::abs(al * gain_ratio - rl);
                                ++cnt;
                            }
                        }
                        if (cnt > 12) {
                            const double avg = sad / cnt;
                            if (avg < best_sad) {
                                best_sad = avg;
                                bdx = dx;
                                bdy = dy;
                            }
                        }
                    }
                }
                grid[gy * grid_w + gx] = {bdx, bdy};
            }
        }
    });
}

void build_local_luma_map_ds4(
    const float* lin_luma,
    int width,
    int height,
    std::vector<float>& out_local_luma
) {
    const int ds_w = std::max(8, width / 4);
    const int ds_h = std::max(8, height / 4);
    std::vector<float> ds(static_cast<size_t>(ds_w) * ds_h);

    optica::parallel_for(0, ds_h, [&](int dy0, int dy1) {
        for (int dy = dy0; dy < dy1; ++dy) {
            const int sy = std::min(height - 1, (dy * height) / ds_h);
            const float* srow = lin_luma + sy * width;
            float* drow = ds.data() + dy * ds_w;
            for (int dx = 0; dx < ds_w; ++dx) {
                const int sx = std::min(width - 1, (dx * width) / ds_w);
                drow[dx] = srow[sx];
            }
        }
    });

    std::vector<float> blurred(static_cast<size_t>(ds_w) * ds_h);
    const int rad = std::clamp(std::min(ds_w, ds_h) / 10, 4, 18);
    // Edge-aware self-guided illumination eliminates dark/bright halos around high-contrast boundaries
    optica_guided_filter(ds.data(), ds.data(), blurred.data(), ds_w, ds_h, rad, 0.025f);

    out_local_luma.resize(static_cast<size_t>(width) * height);
    const float sx_scale = static_cast<float>(ds_w - 1) / std::max(1, width - 1);
    const float sy_scale = static_cast<float>(ds_h - 1) / std::max(1, height - 1);
    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float fy_full = y * sy_scale;
            const int iy0 = std::clamp(static_cast<int>(fy_full), 0, ds_h - 1);
            const int iy1 = std::min(ds_h - 1, iy0 + 1);
            const float fy = fy_full - iy0;
            float* dst_row = out_local_luma.data() + y * width;
            const float* r0 = blurred.data() + iy0 * ds_w;
            const float* r1 = blurred.data() + iy1 * ds_w;
            for (int x = 0; x < width; ++x) {
                const float fx_full = x * sx_scale;
                const int ix0 = std::clamp(static_cast<int>(fx_full), 0, ds_w - 1);
                const int ix1 = std::min(ds_w - 1, ix0 + 1);
                const float fx = fx_full - ix0;
                const float top = r0[ix0] * (1.0f - fx) + r0[ix1] * fx;
                const float bot = r1[ix0] * (1.0f - fx) + r1[ix1] * fx;
                dst_row[x] = top * (1.0f - fy) + bot * fy;
            }
        }
    });
}

// Natural Filmic S-curve: slope 1.0 near zero preserves true blacks, smooth shoulder compresses extended HDR highlights
inline float hdr_filmic_tonemap(float x) {
    if (x <= 0.0f) return 0.0f;
    const float num = x * (2.15f * x + 0.42f);
    const float den = x * (2.15f * x + 0.64f) + 0.42f;
    return optica::clamp01(num / den);
}

void tone_map_linear_hdr_rgba(
    const std::vector<float>& lin_rgb,
    int width,
    int height,
    bool is_multi_frame,
    uint8_t* out_rgba,
    int out_stride_bytes
) {
    const int n = width * height;
    std::vector<float> lin_luma(n);
    optica::parallel_for(0, n, [&](int i0, int i1) {
        for (int i = i0; i < i1; ++i) {
            const int p = i * 3;
            lin_luma[i] = 0.2126f * lin_rgb[p] + 0.7152f * lin_rgb[p + 1] + 0.0722f * lin_rgb[p + 2];
        }
    });

    std::vector<float> local_luma;
    build_local_luma_map_ds4(lin_luma.data(), width, height, local_luma);
    const uint8_t* l2s = optica_linear_to_srgb_lut();

    const float shadow_lift_gain = is_multi_frame ? 0.30f : 0.22f;
    const float highlight_pull_gain = is_multi_frame ? 0.26f : 0.16f;

    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* dst = out_rgba + y * out_stride_bytes;
            for (int x = 0; x < width; ++x) {
                const int i = y * width + x;
                const int p3 = i * 3;
                const int p4 = x * 4;

                const float r = lin_rgb[p3];
                const float g = lin_rgb[p3 + 1];
                const float b = lin_rgb[p3 + 2];
                const float lum = lin_luma[i];
                const float loc = local_luma[i];

                // Rich-black anchored gentle shadow recovery (preserves deep contrast without muddy grey haze)
                const float shadow_zone = (1.0f - optica::smoothstep(0.025f, 0.22f, loc)) *
                    optica::smoothstep(0.012f, 0.055f, lum);
                const float shadow_mult = 1.0f + shadow_zone * shadow_lift_gain;

                // Natural highlight shoulder pull when local illumination is intense
                const float hi_zone = optica::smoothstep(0.55f, 1.45f, loc);
                const float hi_mult = 1.0f - hi_zone * highlight_pull_gain;

                // Subtle organic tonal micro-contrast around guided local luminance
                const float detail_ratio = std::clamp((lum + 0.06f) / (loc + 0.06f), 0.86f, 1.18f);
                const float local_contrast = 1.0f + (detail_ratio - 1.0f) * 0.11f;

                const float exposure_gain = shadow_mult * hi_mult * local_contrast;
                const float adapted_lum = std::max(1e-5f, lum * exposure_gain);
                const float mapped_lum = is_multi_frame
                    ? hdr_filmic_tonemap(adapted_lum)
                    : optica::clamp01((adapted_lum * (1.65f * adapted_lum + 0.56f)) / (adapted_lum * (1.65f * adapted_lum + 0.68f) + 0.56f));

                const float lum_scale = mapped_lum / std::max(1e-5f, lum);
                float out_r = r * lum_scale;
                float out_g = g * lum_scale;
                float out_b = b * lum_scale;

                // Photographic color fidelity with natural highlight desaturation roll-off
                const float sat_gain = (is_multi_frame ? 1.04f : 1.03f) * (1.0f - 0.22f * optica::smoothstep(0.66f, 1.0f, mapped_lum));
                out_r = optica::clamp01(mapped_lum + (out_r - mapped_lum) * sat_gain);
                out_g = optica::clamp01(mapped_lum + (out_g - mapped_lum) * sat_gain);
                out_b = optica::clamp01(mapped_lum + (out_b - mapped_lum) * sat_gain);

                dst[p4] = linear_to_srgb_u8(l2s, out_r);
                dst[p4 + 1] = linear_to_srgb_u8(l2s, out_g);
                dst[p4 + 2] = linear_to_srgb_u8(l2s, out_b);
                dst[p4 + 3] = 255;
            }
        }
    });
}

} // namespace

extern "C" {

void optica_detail_enhance_rgba(
    uint8_t* rgba,
    int width,
    int height,
    int stride_bytes,
    float detail_strength,
    float ca_suppress_strength
) {
    if (!rgba || width < 8 || height < 8) return;

    // Step 1: Extract luminance & edge-aware micro-detail + chromatic aberration (purple/green fringe) suppression
    std::vector<float> luma(width * height);
    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = rgba + y * stride_bytes;
            float* lrow = luma.data() + y * width;
            for (int x = 0; x < width; ++x) {
                const int p = x * 4;
                lrow[x] = (77.0f * row[p] + 150.0f * row[p + 1] + 29.0f * row[p + 2]) / 256.0f;
            }
        }
    });

    std::vector<uint8_t> out(static_cast<size_t>(width) * height * 4);
    const float amount = std::clamp(detail_strength, 0.0f, 0.85f);
    const float ca_amt = std::clamp(ca_suppress_strength, 0.0f, 1.0f);

    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* src_row = rgba + y * stride_bytes;
            uint8_t* dst_row = out.data() + static_cast<size_t>(y) * width * 4;
            if (y == 0 || y == height - 1) {
                std::copy(src_row, src_row + width * 4, dst_row);
                continue;
            }

            const uint8_t* row_u = rgba + (y - 1) * stride_bytes;
            const uint8_t* row_d = rgba + (y + 1) * stride_bytes;
            const float* l_u = luma.data() + (y - 1) * width;
            const float* l_c = luma.data() + y * width;
            const float* l_d = luma.data() + (y + 1) * width;

            for (int x = 0; x < width; ++x) {
                const int p = x * 4;
                if (x == 0 || x == width - 1) {
                    dst_row[p] = src_row[p];
                    dst_row[p + 1] = src_row[p + 1];
                    dst_row[p + 2] = src_row[p + 2];
                    dst_row[p + 3] = src_row[p + 3];
                    continue;
                }

                int r = src_row[p];
                int g = src_row[p + 1];
                int b = src_row[p + 2];
                const int a = src_row[p + 3];

                // Chromatic aberration suppression along high-contrast edges
                const float gx = l_c[x + 1] - l_c[x - 1];
                const float gy = l_d[x] - l_u[x];
                const float edge_mag = std::abs(gx) + std::abs(gy);
                if (ca_amt > 0.01f && edge_mag > 32.0f) {
                    const int rg_c = r - g;
                    const int bg_c = b - g;
                    const int rg_avg = (
                        (src_row[(x - 1) * 4] - src_row[(x - 1) * 4 + 1]) +
                        (src_row[(x + 1) * 4] - src_row[(x + 1) * 4 + 1]) +
                        (row_u[p] - row_u[p + 1]) +
                        (row_d[p] - row_d[p + 1])
                    ) / 4;
                    const int bg_avg = (
                        (src_row[(x - 1) * 4 + 2] - src_row[(x - 1) * 4 + 1]) +
                        (src_row[(x + 1) * 4 + 2] - src_row[(x + 1) * 4 + 1]) +
                        (row_u[p + 2] - row_u[p + 1]) +
                        (row_d[p + 2] - row_d[p + 1])
                    ) / 4;

                    const int fringe_rg = rg_c - rg_avg;
                    const int fringe_bg = bg_c - bg_avg;
                    if (std::abs(fringe_rg) > 10 || std::abs(fringe_bg) > 10) {
                        r = static_cast<int>(std::lround(r - fringe_rg * 0.55f * ca_amt));
                        b = static_cast<int>(std::lround(b - fringe_bg * 0.55f * ca_amt));
                    }
                }

                // Anisotropic edge-directed micro-contrast (skips flat noise floor)
                const float l_center = l_c[x];
                const float l_blur = (
                    l_c[x - 1] + l_c[x + 1] + l_u[x] + l_d[x] +
                    0.5f * (l_u[x - 1] + l_u[x + 1] + l_d[x - 1] + l_d[x + 1])
                ) / 6.0f;

                const float high_freq = l_center - l_blur;
                const float abs_hf = std::abs(high_freq);
                if (amount > 0.01f && abs_hf > 2.8f) {
                    const float edge_mask = std::clamp((abs_hf - 2.8f) / 14.0f, 0.0f, 1.0f);
                    const float delta = std::clamp(high_freq * amount * edge_mask, -22.0f, 22.0f);
                    r = static_cast<int>(std::lround(r + delta));
                    g = static_cast<int>(std::lround(g + delta));
                    b = static_cast<int>(std::lround(b + delta));
                }

                dst_row[p] = optica::clamp_u8(r);
                dst_row[p + 1] = optica::clamp_u8(g);
                dst_row[p + 2] = optica::clamp_u8(b);
                dst_row[p + 3] = static_cast<uint8_t>(a);
            }
        }
    });

    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* src = out.data() + static_cast<size_t>(y) * width * 4;
            uint8_t* dst = rgba + y * stride_bytes;
            std::copy(src, src + width * 4, dst);
        }
    });
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeEnhanceDetailBitmap(
    JNIEnv* env,
    jobject,
    jobject bitmap,
    jfloat detail_strength,
    jfloat ca_suppress_strength
) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return JNI_FALSE;
    }

    optica_detail_enhance_rgba(
        static_cast<uint8_t*>(pixels),
        static_cast<int>(info.width),
        static_cast<int>(info.height),
        static_cast<int>(info.stride),
        detail_strength,
        ca_suppress_strength
    );

    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeApplySingleFrameHdrBitmap(
    JNIEnv* env,
    jobject,
    jobject bitmap
) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    if (w < 16 || h < 16) return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return JNI_FALSE;
    }

    uint8_t* rgba = static_cast<uint8_t*>(pixels);
    const int stride = static_cast<int>(info.stride);
    const float* s2l = optica_srgb_to_linear_lut();

    std::vector<float> lin_rgb(static_cast<size_t>(w) * h * 3);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* srow = rgba + y * stride;
            float* drow = lin_rgb.data() + static_cast<size_t>(y) * w * 3;
            for (int x = 0; x < w; ++x) {
                const int p4 = x * 4;
                const int p3 = x * 3;
                drow[p3] = s2l[srow[p4]];
                drow[p3 + 1] = s2l[srow[p4 + 1]];
                drow[p3 + 2] = s2l[srow[p4 + 2]];
            }
        }
    });

    tone_map_linear_hdr_rgba(lin_rgb, w, h, false, rgba, stride);
    optica_detail_enhance_rgba(rgba, w, h, stride, 0.16f, 0.46f);

    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jlong JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeCreateHdrSession(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_hdr_mutex);
    const jlong id = g_next_hdr_id++;
    g_hdr_sessions[id] = std::make_unique<HdrSession>();
    return id;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativePushHdrFrame(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject bitmap,
    jfloat ev_offset
) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return JNI_FALSE;
    }

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    HdrFrame frame;
    frame.width = w;
    frame.height = h;
    frame.ev_offset = ev_offset;
    frame.rgba.resize(static_cast<size_t>(w) * h * 4);
    frame.luma.resize(static_cast<size_t>(w) * h);

    const uint8_t* src = static_cast<const uint8_t*>(pixels);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* srow = src + y * info.stride;
            uint8_t* drow = frame.rgba.data() + static_cast<size_t>(y) * w * 4;
            float* lrow = frame.luma.data() + y * w;
            std::copy(srow, srow + w * 4, drow);
            for (int x = 0; x < w; ++x) {
                const int p = x * 4;
                lrow[x] = (77.0f * srow[p] + 150.0f * srow[p + 1] + 29.0f * srow[p + 2]) / 256.0f;
            }
        }
    });

    AndroidBitmap_unlockPixels(env, bitmap);

    std::lock_guard<std::mutex> lock(g_hdr_mutex);
    auto it = g_hdr_sessions.find(handle);
    if (it == g_hdr_sessions.end()) return JNI_FALSE;
    it->second->frames.push_back(std::move(frame));
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeExecuteHdrMerge(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject out_bitmap
) {
    if (!out_bitmap) return JNI_FALSE;

    std::unique_ptr<HdrSession> session;
    {
        std::lock_guard<std::mutex> lock(g_hdr_mutex);
        auto it = g_hdr_sessions.find(handle);
        if (it == g_hdr_sessions.end()) return JNI_FALSE;
        session = std::move(it->second);
        g_hdr_sessions.erase(it);
    }
    if (!session || session->frames.empty()) return JNI_FALSE;

    AndroidBitmapInfo out_info{};
    if (AndroidBitmap_getInfo(env, out_bitmap, &out_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (out_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    const int w = session->frames[0].width;
    const int h = session->frames[0].height;
    if (w < 16 || h < 16 || static_cast<int>(out_info.width) != w || static_cast<int>(out_info.height) != h) {
        return JNI_FALSE;
    }

    std::vector<const HdrFrame*> valid;
    for (const auto& f : session->frames) {
        if (f.width == w && f.height == h) valid.push_back(&f);
    }

    // Pick 0 EV anchor frame
    int ref_idx = 0;
    float best_ev_dist = std::abs(valid[0]->ev_offset);
    for (size_t i = 1; i < valid.size(); ++i) {
        const float d = std::abs(valid[i]->ev_offset);
        if (d < best_ev_dist) {
            best_ev_dist = d;
            ref_idx = static_cast<int>(i);
        }
    }
    const HdrFrame* ref = valid[ref_idx];

    constexpr int kTileSize = 64;
    const int grid_w = (w + kTileSize - 1) / kTileSize;
    const int grid_h = (h + kTileSize - 1) / kTileSize;

    std::vector<int> alt_indices;
    std::vector<float> alt_gains;
    std::vector<std::vector<HdrTileVec>> alt_grids;
    for (int i = 0; i < static_cast<int>(valid.size()); ++i) {
        if (i == ref_idx) continue;
        int gdx = 0;
        int gdy = 0;
        hdr_estimate_coarse_translation(*ref, *valid[i], gdx, gdy);
        const float gain = hdr_empirical_gain(*ref, *valid[i], valid[i]->ev_offset);
        std::vector<HdrTileVec> grid;
        hdr_align_local_tiles(*ref, *valid[i], gdx, gdy, gain, kTileSize, grid_w, grid_h, grid);
        alt_indices.push_back(i);
        alt_gains.push_back(gain);
        alt_grids.push_back(std::move(grid));
    }

    const float* s2l = optica_srgb_to_linear_lut();
    std::vector<float> fused_lin(static_cast<size_t>(w) * h * 3);

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int gy = std::clamp(y / kTileSize, 0, grid_h - 1);
            for (int x = 0; x < w; ++x) {
                const int idx = y * w + x;
                const int p4 = idx * 4;
                const int p3 = idx * 3;
                const float rl = ref->luma[idx];

                // Reference contribution drops gracefully in clipped highlights (>230) so -EV pulls real texture
                float w_ref = 1.0f;
                if (rl > 224.0f) {
                    w_ref = 1.0f - 0.86f * optica::smoothstep(224.0f, 252.0f, rl);
                }

                float acc_r = s2l[ref->rgba[p4]] * w_ref;
                float acc_g = s2l[ref->rgba[p4 + 1]] * w_ref;
                float acc_b = s2l[ref->rgba[p4 + 2]] * w_ref;
                float acc_w = w_ref;

                const int gx = std::clamp(x / kTileSize, 0, grid_w - 1);
                const int tidx = gy * grid_w + gx;

                for (size_t k = 0; k < alt_indices.size(); ++k) {
                    const HdrFrame* alt = valid[alt_indices[k]];
                    const HdrTileVec& tv = alt_grids[k][tidx];
                    const int sx = x + tv.dx;
                    const int sy = y + tv.dy;
                    if (sx < 0 || sx >= w || sy < 0 || sy >= h) continue;

                    const int sidx = sy * w + sx;
                    const int ap = sidx * 4;
                    const float al = alt->luma[sidx];
                    const float gain = alt_gains[k];
                    const float ev = alt->ev_offset;

                    // Ghost rejection in overlapping valid dynamic range
                    const float diff = std::abs(al * gain - rl);
                    if (ev < -0.15f) {
                        // Underexposed (-EV): highlight recovery power
                        if (al > 250.0f) continue;
                        const bool ref_clipped = rl >= 238.0f;
                        if (!ref_clipped && diff >= 36.0f) continue;
                        const float ghost_w = ref_clipped ? 1.0f : (diff <= 14.0f ? 1.0f : (36.0f - diff) / 22.0f);
                        const float hi_boost = 0.25f + 2.40f * optica::smoothstep(150.0f, 240.0f, rl);
                        const float w_m = ghost_w * hi_boost;
                        // Recover extended linear HDR intensity (> 1.0) cleanly
                        acc_r += (s2l[alt->rgba[ap]] * gain) * w_m;
                        acc_g += (s2l[alt->rgba[ap + 1]] * gain) * w_m;
                        acc_b += (s2l[alt->rgba[ap + 2]] * gain) * w_m;
                        acc_w += w_m;
                    } else if (ev > 0.15f) {
                        // Overexposed (+EV): shadow detail & low-noise lift
                        if (al > 246.0f || rl > 195.0f) continue;
                        if (diff >= 30.0f) continue;
                        const float ghost_w = (diff <= 12.0f) ? 1.0f : (30.0f - diff) / 18.0f;
                        const float sh_boost = 0.35f + 1.85f * (1.0f - optica::smoothstep(28.0f, 145.0f, rl));
                        const float w_m = ghost_w * sh_boost;
                        acc_r += (s2l[alt->rgba[ap]] * gain) * w_m;
                        acc_g += (s2l[alt->rgba[ap + 1]] * gain) * w_m;
                        acc_b += (s2l[alt->rgba[ap + 2]] * gain) * w_m;
                        acc_w += w_m;
                    } else {
                        if (diff >= 28.0f) continue;
                        const float w_m = (diff <= 10.0f) ? 1.0f : (28.0f - diff) / 18.0f;
                        acc_r += (s2l[alt->rgba[ap]] * gain) * w_m;
                        acc_g += (s2l[alt->rgba[ap + 1]] * gain) * w_m;
                        acc_b += (s2l[alt->rgba[ap + 2]] * gain) * w_m;
                        acc_w += w_m;
                    }
                }

                const float inv_w = 1.0f / std::max(0.05f, acc_w);
                fused_lin[p3] = std::clamp(acc_r * inv_w, 0.0f, 4.0f);
                fused_lin[p3 + 1] = std::clamp(acc_g * inv_w, 0.0f, 4.0f);
                fused_lin[p3 + 2] = std::clamp(acc_b * inv_w, 0.0f, 4.0f);
            }
        }
    });

    void* out_pix = nullptr;
    if (AndroidBitmap_lockPixels(env, out_bitmap, &out_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !out_pix) {
        return JNI_FALSE;
    }
    uint8_t* dst = static_cast<uint8_t*>(out_pix);
    const int out_stride = static_cast<int>(out_info.stride);
    tone_map_linear_hdr_rgba(fused_lin, w, h, true, dst, out_stride);
    optica_detail_enhance_rgba(dst, w, h, out_stride, 0.18f, 0.50f);

    AndroidBitmap_unlockPixels(env, out_bitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT void JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeReleaseHdrSession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    std::lock_guard<std::mutex> lock(g_hdr_mutex);
    g_hdr_sessions.erase(handle);
}

} // extern "C"
