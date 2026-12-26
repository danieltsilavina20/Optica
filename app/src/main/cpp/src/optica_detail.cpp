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
    const float* s2l = optica_srgb_to_linear_lut();
    double sum_r = 0.0;
    double sum_a = 0.0;
    int cnt = 0;
    for (size_t i = 0; i < ref.luma.size(); i += 12) {
        const float rl = ref.luma[i];
        const float al = alt.luma[i];
        if (rl >= 24.0f && rl <= 216.0f && al >= 16.0f && al <= 228.0f) {
            sum_r += s2l[std::clamp(static_cast<int>(rl + 0.5f), 0, 255)];
            sum_a += s2l[std::clamp(static_cast<int>(al + 0.5f), 0, 255)];
            ++cnt;
        }
    }
    if (cnt >= 64 && sum_a > 0.25) {
        return std::clamp(static_cast<float>(sum_r / sum_a), 0.18f, 6.0f);
    }
    if (std::abs(ev_offset) > 0.05f) {
        return std::clamp(std::pow(2.0f, -ev_offset), 0.18f, 6.0f);
    }
    const float rm = s2l[std::clamp(static_cast<int>(hdr_mean_mid_luma(ref) + 0.5f), 0, 255)];
    const float am = std::max(1e-3f, s2l[std::clamp(static_cast<int>(hdr_mean_mid_luma(alt) + 0.5f), 0, 255)]);
    return std::clamp(rm / am, 0.18f, 6.0f);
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
    // Unclamped edge-aware guided illumination prevents posterizing linear HDR highlights > 1.0
    optica_guided_filter_unclamped(ds.data(), ds.data(), blurred.data(), ds_w, ds_h, rad, 0.048f);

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

// Black-point toe anchor + C1-smooth white-preserving rational shoulder at 0.62 linear.
inline float hdr_filmic_tonemap(float x) {
    if (x <= 0.0f) return 0.0f;
    const float toe = 1.0f - 0.14f * (1.0f - optica::smoothstep(0.0f, 0.10f, x));
    const float y = x * toe;
    if (y <= 0.62f) return y;
    const float over = y - 0.62f;
    return optica::clamp01(0.62f + 0.38f * (over / (over + 0.38f)));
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

    // Gentle neutral-midtone WB nudge calms slight indoor magenta/pink/green casts without altering wood or skin
    double wb_r_sum = 0.0, wb_g_sum = 0.0, wb_b_sum = 0.0;
    int wb_cnt = 0;
    const int wb_step = std::max(4, n / 12000);
    for (int i = 0; i < n; i += wb_step) {
        const float lum = lin_luma[i];
        if (lum < 0.15f || lum > 0.85f) continue;
        const int p = i * 3;
        const float r = lin_rgb[p];
        const float g = lin_rgb[p + 1];
        const float b = lin_rgb[p + 2];
        const float hi = std::max(r, std::max(g, b));
        const float lo = std::min(r, std::min(g, b));
        if ((hi - lo) / std::max(0.05f, lum) < 0.14f) {
            wb_r_sum += r;
            wb_g_sum += g;
            wb_b_sum += b;
            wb_cnt++;
        }
    }
    float wb_r = 1.0f, wb_g = 1.0f, wb_b = 1.0f;
    if (wb_cnt >= 48) {
        const float avg_r = static_cast<float>(wb_r_sum / wb_cnt);
        const float avg_g = static_cast<float>(wb_g_sum / wb_cnt);
        const float avg_b = static_cast<float>(wb_b_sum / wb_cnt);
        const float avg_m = (avg_r + avg_g + avg_b) / 3.0f;
        if (avg_m > 0.05f) {
            wb_r = 1.0f + (std::clamp(avg_m / std::max(0.05f, avg_r), 0.95f, 1.05f) - 1.0f) * 0.45f;
            wb_g = 1.0f + (std::clamp(avg_m / std::max(0.05f, avg_g), 0.95f, 1.05f) - 1.0f) * 0.45f;
            wb_b = 1.0f + (std::clamp(avg_m / std::max(0.05f, avg_b), 0.95f, 1.05f) - 1.0f) * 0.45f;
        }
    }

    std::vector<float> local_luma;
    build_local_luma_map_ds4(lin_luma.data(), width, height, local_luma);
    const uint8_t* l2s = optica_linear_to_srgb_lut();

    const float ev_open_gain = is_multi_frame ? 1.02f : 1.00f;
    const float shadow_lift_gain = is_multi_frame ? 0.22f : 0.16f;
    const float highlight_pull_gain = is_multi_frame ? 0.22f : 0.18f;
    const float local_gain = is_multi_frame ? 0.22f : 0.18f;
    const float sat_base = is_multi_frame ? 1.07f : 1.05f;

    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* dst = out_rgba + y * out_stride_bytes;
            for (int x = 0; x < width; ++x) {
                const int i = y * width + x;
                const int p3 = i * 3;
                const int p4 = x * 4;

                const float r = lin_rgb[p3] * wb_r;
                const float g = lin_rgb[p3 + 1] * wb_g;
                const float b = lin_rgb[p3 + 2] * wb_b;
                const float lum = std::max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b);
                const float loc = local_luma[i];

                // Clean black-point anchor + subtle midtone S-curve snap for dimensional depth
                const float black_toe = 1.0f - 0.10f * (1.0f - optica::smoothstep(0.0f, 0.07f, lum));
                const float s_mid = 1.0f + 0.045f * (optica::smoothstep(0.22f, 0.62f, lum) - (1.0f - optica::smoothstep(0.03f, 0.20f, lum)));

                // Controlled shadow recovery avoids grey indoor haze
                const float shadow_zone = (1.0f - optica::smoothstep(0.04f, 0.26f, loc)) *
                    optica::smoothstep(0.012f, 0.055f, lum);
                const float shadow_mult = 1.0f + shadow_zone * shadow_lift_gain;

                // Silky highlight roll-off preserves bright walls, windows, and skin
                const float hi_zone = optica::smoothstep(0.52f, 1.38f, loc);
                const float hi_mult = 1.0f - hi_zone * highlight_pull_gain;
                const float px_hi = 1.0f - 0.07f * optica::smoothstep(0.66f, 1.32f, lum);

                // Crisp edge-aware local micro-contrast
                const float detail_ratio = std::clamp((lum + 0.07f) / (loc + 0.07f), 0.86f, 1.18f);
                const float snr_gate = optica::smoothstep(0.022f, 0.09f, lum) *
                    (1.0f - 0.45f * optica::smoothstep(0.76f, 1.0f, lum));
                const float local_contrast = 1.0f + (detail_ratio - 1.0f) * (local_gain * snr_gate);

                const float adapted_lum = std::max(1e-5f, lum * ev_open_gain * black_toe * s_mid * shadow_mult * hi_mult * px_hi * local_contrast);
                const float mapped_lum = hdr_filmic_tonemap(adapted_lum);

                const float lum_scale = mapped_lum / lum;
                float out_r = r * lum_scale;
                float out_g = g * lum_scale;
                float out_b = b * lum_scale;

                const float hi_desat = 1.0f - 0.08f * optica::smoothstep(0.80f, 1.0f, mapped_lum);
                const float sh_desat = 0.94f + 0.06f * optica::smoothstep(0.02f, 0.14f, mapped_lum);
                const float sat_gain = sat_base * hi_desat * sh_desat;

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

                // Dual-scale Leica tactile micro-contrast (1px fine + 2px structure) with highlight halo limiter
                const float l_center = l_c[x];
                const float l_blur1 = (
                    l_c[x - 1] + l_c[x + 1] + l_u[x] + l_d[x] +
                    0.5f * (l_u[x - 1] + l_u[x + 1] + l_d[x - 1] + l_d[x + 1])
                ) / 6.0f;
                const int xm2 = std::max(0, x - 2);
                const int xp2 = std::min(width - 1, x + 2);
                const float* l_u2 = luma.data() + std::max(0, y - 2) * width;
                const float* l_d2 = luma.data() + std::min(height - 1, y + 2) * width;
                const float l_blur2 = 0.25f * (l_c[xm2] + l_c[xp2] + l_u2[x] + l_d2[x]);

                const float hf1 = l_center - l_blur1;
                const float hf2 = l_center - l_blur2;
                const float edge_e = std::max(std::abs(hf1), std::abs(hf2));
                // Shadow-adaptive noise coring: spotless darks & flat skies, crisp subtle texture on edges
                const float coring = (l_center < 46.0f) ? 6.2f : ((l_center < 104.0f) ? 4.2f : 3.0f);
                if (amount > 0.01f && edge_e > coring) {
                    const float edge_mask = std::clamp((edge_e - coring) / 14.0f, 0.0f, 1.0f);
                    const float hi_halo_guard = 1.0f - 0.45f * optica::smoothstep(190.0f, 246.0f, l_center);
                    const float delta = std::clamp(
                        (hf1 * 0.68f + hf2 * 0.36f) * amount * edge_mask * hi_halo_guard,
                        -10.0f,
                        10.0f
                    );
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
    optica_detail_enhance_rgba(rgba, w, h, stride, 0.09f, 0.42f);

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
    std::vector<float> alt_srgb_gains;
    std::vector<std::vector<HdrTileVec>> alt_grids;
    for (int i = 0; i < static_cast<int>(valid.size()); ++i) {
        if (i == ref_idx) continue;
        int gdx = 0;
        int gdy = 0;
        hdr_estimate_coarse_translation(*ref, *valid[i], gdx, gdy);
        const float gain = hdr_empirical_gain(*ref, *valid[i], valid[i]->ev_offset);
        const float srgb_gain = std::pow(gain, 1.0f / 2.2f);
        std::vector<HdrTileVec> grid;
        hdr_align_local_tiles(*ref, *valid[i], gdx, gdy, srgb_gain, kTileSize, grid_w, grid_h, grid);
        alt_indices.push_back(i);
        alt_gains.push_back(gain);
        alt_srgb_gains.push_back(srgb_gain);
        alt_grids.push_back(std::move(grid));
    }

    const float* s2l = optica_srgb_to_linear_lut();
    std::vector<float> fused_lin(static_cast<size_t>(w) * h * 3);

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float fgy = (static_cast<float>(y) + 0.5f) / static_cast<float>(kTileSize) - 0.5f;
            const int gy0 = std::clamp(static_cast<int>(std::floor(fgy)), 0, grid_h - 1);
            const int gy1 = std::min(grid_h - 1, gy0 + 1);
            const float ty = optica::clamp01(fgy - static_cast<float>(gy0));
            for (int x = 0; x < w; ++x) {
                const int idx = y * w + x;
                const int p4 = idx * 4;
                const int p3 = idx * 3;
                const float rl = ref->luma[idx];

                // Reference contribution drops gracefully in clipped highlights (>224) so -EV pulls real texture
                float w_ref = 1.0f;
                if (rl > 224.0f) {
                    w_ref = 1.0f - 0.86f * optica::smoothstep(224.0f, 252.0f, rl);
                }

                float acc_r = s2l[ref->rgba[p4]] * w_ref;
                float acc_g = s2l[ref->rgba[p4 + 1]] * w_ref;
                float acc_b = s2l[ref->rgba[p4 + 2]] * w_ref;
                float acc_w = w_ref;

                const float fgx = (static_cast<float>(x) + 0.5f) / static_cast<float>(kTileSize) - 0.5f;
                const int gx0 = std::clamp(static_cast<int>(std::floor(fgx)), 0, grid_w - 1);
                const int gx1 = std::min(grid_w - 1, gx0 + 1);
                const float tx = optica::clamp01(fgx - static_cast<float>(gx0));

                for (size_t k = 0; k < alt_indices.size(); ++k) {
                    const HdrFrame* alt = valid[alt_indices[k]];
                    const auto& g = alt_grids[k];
                    const HdrTileVec& v00 = g[gy0 * grid_w + gx0];
                    const HdrTileVec& v10 = g[gy0 * grid_w + gx1];
                    const HdrTileVec& v01 = g[gy1 * grid_w + gx0];
                    const HdrTileVec& v11 = g[gy1 * grid_w + gx1];
                    // Bilinearly interpolated tile shift eliminates hard 64x64 square alignment seams
                    const float fdx = (v00.dx * (1.0f - tx) + v10.dx * tx) * (1.0f - ty) +
                        (v01.dx * (1.0f - tx) + v11.dx * tx) * ty;
                    const float fdy = (v00.dy * (1.0f - tx) + v10.dy * tx) * (1.0f - ty) +
                        (v01.dy * (1.0f - tx) + v11.dy * tx) * ty;
                    // Bilinear sub-pixel sampling prevents softness on fine textures
                    const float fsx = static_cast<float>(x) + fdx;
                    const float fsy = static_cast<float>(y) + fdy;
                    if (fsx < 0.0f || fsx >= static_cast<float>(w - 1) ||
                        fsy < 0.0f || fsy >= static_cast<float>(h - 1)) {
                        continue;
                    }
                    const int sx0 = static_cast<int>(std::floor(fsx));
                    const int sy0 = static_cast<int>(std::floor(fsy));
                    const float fx = fsx - static_cast<float>(sx0);
                    const float fy = fsy - static_cast<float>(sy0);
                    const float w00 = (1.0f - fx) * (1.0f - fy);
                    const float w10 = fx * (1.0f - fy);
                    const float w01 = (1.0f - fx) * fy;
                    const float w11 = fx * fy;

                    const int i00 = sy0 * w + sx0;
                    const int i10 = i00 + 1;
                    const int i01 = i00 + w;
                    const int i11 = i01 + 1;
                    const uint8_t* rp = ref->rgba.data() + p4;
                    const uint8_t* p00 = alt->rgba.data() + i00 * 4;
                    const uint8_t* p10 = alt->rgba.data() + i10 * 4;
                    const uint8_t* p01 = alt->rgba.data() + i01 * 4;
                    const uint8_t* p11 = alt->rgba.data() + i11 * 4;

                    const float al = w00 * alt->luma[i00] + w10 * alt->luma[i10] +
                        w01 * alt->luma[i01] + w11 * alt->luma[i11];
                    const float ar_s = w00 * p00[0] + w10 * p10[0] + w01 * p01[0] + w11 * p11[0];
                    const float ag_s = w00 * p00[1] + w10 * p10[1] + w01 * p01[1] + w11 * p11[1];
                    const float ab_s = w00 * p00[2] + w10 * p10[2] + w01 * p01[2] + w11 * p11[2];

                    const float gain = alt_gains[k];
                    const float srgb_gain = alt_srgb_gains[k];
                    const float ev = alt->ev_offset;

                    // Joint luma + chroma Tukey biweight with hard zero cutoff (eliminates double exposures)
                    const float l_diff = std::abs(al * srgb_gain - rl);
                    const float c_rg = std::abs((ar_s - ag_s) * srgb_gain - static_cast<float>(rp[0] - rp[1]));
                    const float c_bg = std::abs((ab_s - ag_s) * srgb_gain - static_cast<float>(rp[2] - rp[1]));
                    const float c_diff = 0.5f * (c_rg + c_bg);
                    const float l_sigma = (ev < -0.15f) ? 13.0f : 10.5f;
                    const float r_joint = std::max(l_diff / l_sigma, c_diff / 12.0f) / 2.2f;
                    float gw = 0.0f;
                    if (r_joint < 1.0f) {
                        const float t = 1.0f - r_joint * r_joint;
                        gw = t * t;
                    }

                    float w_m = 0.0f;
                    if (ev < -0.15f) {
                        const float valid_alt = 1.0f - optica::smoothstep(240.0f, 253.0f, al);
                        const float chroma_ok = 1.0f - optica::smoothstep(14.0f, 34.0f, c_diff);
                        const float clip_pull = optica::smoothstep(228.0f, 250.0f, rl) * chroma_ok;
                        const float g_eff = std::max(gw, clip_pull);
                        w_m = valid_alt * g_eff * (0.08f + 2.25f * optica::smoothstep(196.0f, 248.0f, rl));
                    } else if (ev > 0.15f) {
                        const float valid_alt = 1.0f - optica::smoothstep(228.0f, 246.0f, al);
                        const float shadow_zone = 1.0f - optica::smoothstep(28.0f, 148.0f, rl);
                        w_m = valid_alt * gw * (0.12f + 1.45f * shadow_zone);
                    } else {
                        w_m = gw;
                    }
                    if (w_m <= 0.008f) continue;
                    const float ar = w00 * s2l[p00[0]] + w10 * s2l[p10[0]] + w01 * s2l[p01[0]] + w11 * s2l[p11[0]];
                    const float ag = w00 * s2l[p00[1]] + w10 * s2l[p10[1]] + w01 * s2l[p01[1]] + w11 * s2l[p11[1]];
                    const float ab = w00 * s2l[p00[2]] + w10 * s2l[p10[2]] + w01 * s2l[p01[2]] + w11 * s2l[p11[2]];
                    acc_r += (ar * gain) * w_m;
                    acc_g += (ag * gain) * w_m;
                    acc_b += (ab * gain) * w_m;
                    acc_w += w_m;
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
    optica_detail_enhance_rgba(dst, w, h, out_stride, 0.08f, 0.42f);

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

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeAnalyzeAiSceneMetricsBitmap(
    JNIEnv* env,
    jobject,
    jobject bitmap,
    jfloatArray out_metrics
) {
    if (!bitmap || !out_metrics) return JNI_FALSE;
    if (env->GetArrayLength(out_metrics) < 8) return JNI_FALSE;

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
    const uint8_t* base = static_cast<const uint8_t*>(pixels);

    int hist[64] = {0};
    double luma_sum = 0.0;
    int total_samples = 0;
    int dark_hits = 0;
    int sunset_hits = 0;
    int upper_samples = 0;
    int sky_blue_hits = 0;
    int foliage_hits = 0;
    int bimodal_bw_hits = 0;
    int doc_edge_hits = 0;
    int center_edge_samples = 0;
    double center_edge_sum = 0.0;

    const int step_y = std::max(1, h / 120);
    const int step_x = std::max(1, w / 120);

    for (int y = 1; y < h - 1; y += step_y) {
        const uint8_t* row = base + y * info.stride;
        const uint8_t* row_dn = base + (y + 1) * info.stride;
        const bool is_upper = y < (h * 48) / 100;
        const bool is_center = y >= h / 4 && y <= (h * 3) / 4;

        for (int x = 1; x < w - 1; x += step_x) {
            const int p = x * 4;
            const int r = row[p];
            const int g = row[p + 1];
            const int b = row[p + 2];
            const float luma = (77.0f * r + 150.0f * g + 29.0f * b) / 256.0f;

            luma_sum += luma;
            total_samples++;
            const int hbin = std::clamp(static_cast<int>(luma) >> 2, 0, 63);
            hist[hbin]++;
            if (luma < 44.0f) dark_hits++;

            const int max_c = std::max({r, g, b});
            const int min_c = std::min({r, g, b});
            const int sat = max_c - min_c;

            if (is_upper) {
                upper_samples++;
                // Golden-hour / sunset sky warm gradient (rich orange/amber/rose without indoor tungsten skin bias)
                if (r > b + 28 && r >= g + 8 && sat >= 36 && luma > 52.0f && luma < 236.0f) {
                    sunset_hits++;
                }
                // Clear azure sky signature
                if (b > r + 18 && b >= g + 4 && luma > 70.0f && luma < 245.0f) {
                    sky_blue_hits++;
                }
            }

            // Chlorophyll green foliage
            if (g > r + 10 && g > b + 10 && sat >= 20) {
                foliage_hits++;
            }

            // High-contrast printed paper / ink edges
            const int pr = (x + 1) * 4;
            const float l_r = (77.0f * row[pr] + 150.0f * row[pr + 1] + 29.0f * row[pr + 2]) / 256.0f;
            const float l_d = (77.0f * row_dn[p] + 150.0f * row_dn[p + 1] + 29.0f * row_dn[p + 2]) / 256.0f;
            const float edge = std::abs(luma - l_r) + std::abs(luma - l_d);

            if ((luma > 165.0f && sat < 34) || (luma < 68.0f && sat < 36)) {
                bimodal_bw_hits++;
            }
            if (edge > 34.0f && sat < 40) {
                doc_edge_hits++;
            }

            if (is_center && x >= w / 4 && x <= (w * 3) / 4) {
                center_edge_sum += edge;
                center_edge_samples++;
            }
        }
    }

    AndroidBitmap_unlockPixels(env, bitmap);

    const float denom = static_cast<float>(std::max(1, total_samples));
    const float u_denom = static_cast<float>(std::max(1, upper_samples));

    int p05_bin = 0;
    int p95_bin = 63;
    int acc = 0;
    const int p05_t = std::max(1, total_samples / 20);
    const int p95_t = std::max(1, (total_samples * 19) / 20);
    for (int i = 0; i < 64; ++i) {
        acc += hist[i];
        if (acc >= p05_t) {
            p05_bin = i;
            break;
        }
    }
    acc = 0;
    for (int i = 0; i < 64; ++i) {
        acc += hist[i];
        if (acc >= p95_t) {
            p95_bin = i;
            break;
        }
    }

    const float mean_luma = optica::clamp01(static_cast<float>(luma_sum / (denom * 255.0)));
    const float warm_sunset = optica::clamp01((sunset_hits / u_denom) * 1.45f);
    const float sky_blue = optica::clamp01(sky_blue_hits / u_denom);
    const float foliage = optica::clamp01(foliage_hits / denom);
    const float text_contrast = optica::clamp01(
        (bimodal_bw_hits / denom) * 0.55f + (doc_edge_hits / denom) * 3.8f
    );
    const float dr_span = optica::clamp01(static_cast<float>(p95_bin - p05_bin) / 58.0f);
    const float low_light = optica::clamp01((dark_hits / denom) * 0.72f + (1.0f - mean_luma) * 0.45f);
    const float center_sharp = optica::clamp01(
        static_cast<float>(center_edge_sum / std::max(1, center_edge_samples)) / 42.0f
    );

    float metrics[8] = {
        mean_luma,
        warm_sunset,
        sky_blue,
        foliage,
        text_contrast,
        dr_span,
        low_light,
        center_sharp,
    };
    env->SetFloatArrayRegion(out_metrics, 0, 8, metrics);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeApplyAiSceneGradingBitmap(
    JNIEnv* env,
    jobject,
    jobject bitmap,
    jint scene_ordinal
) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    if (w < 8 || h < 8) return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return JNI_FALSE;
    }
    uint8_t* rgba = static_cast<uint8_t*>(pixels);
    const int stride = static_cast<int>(info.stride);

    // Scene ordinals match AiCamScene: 0=STANDARD, 4=LANDSCAPE, 5=SUNSET, 6=ARCHITECTURE, 7=MACRO, 8=FOOD, 9=DOCUMENT
    const float* s2l = optica_srgb_to_linear_lut();
    const uint8_t* l2s = optica_linear_to_srgb_lut();

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* row = rgba + y * stride;
            const float ny = static_cast<float>(y) / std::max(1, h - 1);
            for (int x = 0; x < w; ++x) {
                const int p = x * 4;
                float r = s2l[row[p]];
                float g = s2l[row[p + 1]];
                float b = s2l[row[p + 2]];
                float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;

                if (scene_ordinal == 5) {
                    // Sunset: filmic warm sky upper half + clean shadow contrast without plastic tint
                    const float sky_w = 1.0f - optica::smoothstep(0.15f, 0.75f, ny);
                    r *= (1.0f + 0.07f * sky_w);
                    g *= (1.0f + 0.02f * sky_w);
                    b *= (1.0f - 0.05f * sky_w);
                    lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    const float sat = 1.06f * (1.0f - 0.16f * optica::smoothstep(0.68f, 1.0f, lum));
                    r = optica::clamp01(lum + (r - lum) * sat);
                    g = optica::clamp01(lum + (g - lum) * sat);
                    b = optica::clamp01(lum + (b - lum) * sat);
                } else if (scene_ordinal == 9) {
                    // Document: crisp black ink anchor + clean paper luminance lift
                    const float t_lum = optica::clamp01((lum - 0.02f) * 1.12f);
                    const float contrast = t_lum * t_lum * (3.0f - 2.0f * t_lum);
                    const float blend = lum * 0.45f + contrast * 0.55f;
                    const float sc = blend / std::max(1e-4f, lum);
                    r = optica::clamp01(r * sc);
                    g = optica::clamp01(g * sc);
                    b = optica::clamp01(b * sc);
                } else if (scene_ordinal == 4 || scene_ordinal == 6) {
                    // Landscape / Architecture: subtle polarization depth + rich tonal micro-contrast
                    const float sat = 1.05f * (1.0f - 0.18f * optica::smoothstep(0.70f, 1.0f, lum));
                    r = optica::clamp01(lum + (r - lum) * sat);
                    g = optica::clamp01(lum + (g - lum) * sat);
                    b = optica::clamp01(lum + (b - lum) * sat);
                } else if (scene_ordinal == 8) {
                    // Food: gentle warm appetizing midtone luminance
                    r = optica::clamp01(r * 1.03f);
                    g = optica::clamp01(g * 1.015f);
                    b = optica::clamp01(b * 0.98f);
                }

                row[p] = linear_to_srgb_u8(l2s, r);
                row[p + 1] = linear_to_srgb_u8(l2s, g);
                row[p + 2] = linear_to_srgb_u8(l2s, b);
            }
        }
    });

    const float detail_amt = (scene_ordinal == 9) ? 0.14f : (scene_ordinal == 7 ? 0.12f : 0.09f);
    optica_detail_enhance_rgba(rgba, w, h, stride, detail_amt, 0.42f);

    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

} // extern "C"
