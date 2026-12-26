#include "optica_core.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

namespace {

struct RgbFrame {
    int width = 0;
    int height = 0;
    std::vector<uint8_t> rgb;   // 3 bytes/px packed RGB in native heap (zero JVM heap pressure)
    std::vector<uint8_t> luma;  // 1 byte/px luma for fast pyramidal tile alignment
};

struct MfsrSession {
    std::vector<RgbFrame> frames;
};

std::mutex g_mfsr_mutex;
long g_next_mfsr_id = 1;
std::unordered_map<long, std::unique_ptr<MfsrSession>> g_mfsr_sessions;

double frame_sharpness_energy(const RgbFrame& f) {
    const int w = f.width;
    const int h = f.height;
    if (w < 8 || h < 8) return 0.0;
    const int x0 = w / 4;
    const int x1 = (w * 3) / 4;
    const int y0 = h / 4;
    const int y1 = (h * 3) / 4;
    double energy = 0.0;
    for (int y = y0; y < y1; y += 2) {
        const uint8_t* row = f.luma.data() + y * w;
        const uint8_t* row_u = f.luma.data() + (y - 1) * w;
        const uint8_t* row_d = f.luma.data() + (y + 1) * w;
        for (int x = x0; x < x1; x += 2) {
            const int gx = std::abs(static_cast<int>(row[x + 1]) - static_cast<int>(row[x - 1]));
            const int gy = std::abs(static_cast<int>(row_d[x]) - static_cast<int>(row_u[x]));
            energy += gx + gy;
        }
    }
    return energy;
}

void estimate_global_shift(
    const RgbFrame& ref,
    const RgbFrame& alt,
    int& out_dx,
    int& out_dy
) {
    const int w = ref.width;
    const int h = ref.height;
    const int step = std::max(1, w / 200);
    const int cw = std::max(16, w / step);
    const int ch = std::max(16, h / step);

    std::vector<int16_t> rc(cw * ch), ac(cw * ch);
    for (int cy = 0; cy < ch; ++cy) {
        const int sy = std::min(h - 1, cy * step);
        for (int cx = 0; cx < cw; ++cx) {
            const int sx = std::min(w - 1, cx * step);
            rc[cy * cw + cx] = ref.luma[sy * w + sx];
            ac[cy * cw + cx] = alt.luma[sy * w + sx];
        }
    }

    const int max_s = std::clamp(std::min(32 / step, std::min(cw, ch) / 6), 2, 10);
    const int mx = std::clamp(std::max(max_s + 2, cw / 6), max_s, std::max(max_s, cw / 2 - 2));
    const int my = std::clamp(std::max(max_s + 2, ch / 6), max_s, std::max(max_s, ch / 2 - 2));

    int best_cx = 0, best_cy = 0;
    double best_sad = 1e18;
    for (int dy = -max_s; dy <= max_s; ++dy) {
        for (int dx = -max_s; dx <= max_s; ++dx) {
            double sad = 0.0;
            int cnt = 0;
            for (int cy = my; cy < ch - my; ++cy) {
                for (int cx = mx; cx < cw - mx; ++cx) {
                    const int ay = cy + dy;
                    const int ax = cx + dx;
                    if (ay < 0 || ay >= ch || ax < 0 || ax >= cw) continue;
                    sad += std::abs(ac[ay * cw + ax] - rc[cy * cw + cx]);
                    ++cnt;
                }
            }
            if (cnt > 0) {
                const double avg = sad / static_cast<double>(cnt);
                if (avg < best_sad) {
                    best_sad = avg;
                    best_cx = dx;
                    best_cy = dy;
                }
            }
        }
    }

    const int base_dx = best_cx * step;
    const int base_dy = best_cy * step;
    const int fr = std::clamp(step / 2 + 2, 2, 5);
    const int fmx = std::min(w / 2 - 2, std::max(std::abs(base_dx) + fr + 2, w / 4));
    const int fmy = std::min(h / 2 - 2, std::max(std::abs(base_dy) + fr + 2, h / 4));
    const int fstep = (std::min(w, h) < 320) ? 2 : 4;

    int best_dx = base_dx, best_dy = base_dy;
    double best_fsad = 1e18;
    for (int dy = base_dy - fr; dy <= base_dy + fr; ++dy) {
        for (int dx = base_dx - fr; dx <= base_dx + fr; ++dx) {
            double sad = 0.0;
            int cnt = 0;
            for (int y = std::max(0, fmy); y < h - std::max(0, fmy); y += fstep) {
                const int ay = y + dy;
                if (ay < 0 || ay >= h) continue;
                for (int x = std::max(0, fmx); x < w - std::max(0, fmx); x += fstep) {
                    const int ax = x + dx;
                    if (ax < 0 || ax >= w) continue;
                    sad += std::abs(static_cast<int>(alt.luma[ay * w + ax]) -
                                    static_cast<int>(ref.luma[y * w + x]));
                    ++cnt;
                }
            }
            if (cnt > 0) {
                const double avg = sad / static_cast<double>(cnt);
                if (avg < best_fsad) {
                    best_fsad = avg;
                    best_dx = dx;
                    best_dy = dy;
                }
            }
        }
    }
    out_dx = best_dx;
    out_dy = best_dy;
}

struct SubPixelShift {
    float dx = 0.0f;
    float dy = 0.0f;
};

// Local tile sub-pixel alignment with quadratic parabola interpolation (quarter-pixel accuracy)
void compute_tile_alignment_grid(
    const RgbFrame& ref,
    const RgbFrame& alt,
    int base_dx,
    int base_dy,
    int tile_size,
    int grid_w,
    int grid_h,
    std::vector<SubPixelShift>& out_grid
) {
    out_grid.resize(static_cast<size_t>(grid_w) * grid_h);
    const int w = ref.width;
    const int h = ref.height;
    const int search_r = 4;

    optica::parallel_for(0, grid_h, [&](int gy0, int gy1) {
        for (int gy = gy0; gy < gy1; ++gy) {
            const int y_start = gy * tile_size;
            const int y_end = std::min(h, y_start + tile_size);
            for (int gx = 0; gx < grid_w; ++gx) {
                const int x_start = gx * tile_size;
                const int x_end = std::min(w, x_start + tile_size);

                float sad_grid[9][9];
                int best_ox = 0, best_oy = 0;
                float best_sad = 1e18f;

                for (int oy = -search_r; oy <= search_r; ++oy) {
                    for (int ox = -search_r; ox <= search_r; ++ox) {
                        const int dx = base_dx + ox;
                        const int dy = base_dy + oy;
                        int sad = 0;
                        int cnt = 0;
                        for (int y = y_start; y < y_end; y += 2) {
                            const int sy = y + dy;
                            if (sy < 0 || sy >= h) continue;
                            const uint8_t* rrow = ref.luma.data() + y * w;
                            const uint8_t* arow = alt.luma.data() + sy * w;
                            int x = x_start;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
                            uint32x4_t v_acc = vdupq_n_u32(0);
                            const int safe_end = std::min(x_end, dx >= 0 ? (w - dx) : w);
                            const int safe_start = std::max(x_start, dx < 0 ? -dx : 0);
                            if (safe_start > x) {
                                x = safe_start;
                            }
                            for (; x + 16 <= safe_end; x += 16) {
                                const uint8x8x2_t rv = vld2_u8(rrow + x);
                                const uint8x8x2_t av = vld2_u8(arow + x + dx);
                                const uint16x8_t diff = vabdl_u8(av.val[0], rv.val[0]);
                                v_acc = vpadalq_u16(v_acc, diff);
                                cnt += 8;
                            }
                            const uint32x2_t sum2 = vadd_u32(vget_low_u32(v_acc), vget_high_u32(v_acc));
                            sad += static_cast<int>(vget_lane_u32(vpadd_u32(sum2, sum2), 0));
                            for (; x < safe_end; x += 2) {
                                sad += std::abs(static_cast<int>(arow[x + dx]) - static_cast<int>(rrow[x]));
                                ++cnt;
                            }
#else
                            for (; x < x_end; x += 2) {
                                const int sx = x + dx;
                                if (sx < 0 || sx >= w) continue;
                                sad += std::abs(static_cast<int>(arow[sx]) - static_cast<int>(rrow[x]));
                                ++cnt;
                            }
#endif
                        }
                        const float avg = cnt > 16 ? static_cast<float>(sad) / cnt : 1e9f;
                        sad_grid[oy + search_r][ox + search_r] = avg;
                        if (avg < best_sad) {
                            best_sad = avg;
                            best_ox = ox;
                            best_oy = oy;
                        }
                    }
                }

                float sub_x = static_cast<float>(best_ox);
                float sub_y = static_cast<float>(best_oy);
                if (best_ox > -search_r && best_ox < search_r) {
                    const float l = sad_grid[best_oy + search_r][best_ox + search_r - 1];
                    const float c = sad_grid[best_oy + search_r][best_ox + search_r];
                    const float r = sad_grid[best_oy + search_r][best_ox + search_r + 1];
                    const float denom = 2.0f * (l - 2.0f * c + r);
                    if (denom > 1e-4f) {
                        sub_x += std::clamp((l - r) / denom, -0.5f, 0.5f);
                    }
                }
                if (best_oy > -search_r && best_oy < search_r) {
                    const float u = sad_grid[best_oy + search_r - 1][best_ox + search_r];
                    const float c = sad_grid[best_oy + search_r][best_ox + search_r];
                    const float d = sad_grid[best_oy + search_r + 1][best_ox + search_r];
                    const float denom = 2.0f * (u - 2.0f * c + d);
                    if (denom > 1e-4f) {
                        sub_y += std::clamp((u - d) / denom, -0.5f, 0.5f);
                    }
                }
                out_grid[gy * grid_w + gx] = {base_dx + sub_x, base_dy + sub_y};
            }
        }
    });
}

inline float catmull_rom(float x) {
    const float ax = std::abs(x);
    if (ax < 1.0f) {
        return 1.5f * ax * ax * ax - 2.5f * ax * ax + 1.0f;
    }
    if (ax < 2.0f) {
        return -0.5f * ax * ax * ax + 2.5f * ax * ax - 4.0f * ax + 2.0f;
    }
    return 0.0f;
}

inline void sample_bilinear_rgb(
    const RgbFrame& f,
    float fx,
    float fy,
    float& out_r,
    float& out_g,
    float& out_b,
    float& out_luma
) {
    const float cx = std::clamp(fx, 0.0f, static_cast<float>(f.width - 1));
    const float cy = std::clamp(fy, 0.0f, static_cast<float>(f.height - 1));
    const int x0 = static_cast<int>(cx);
    const int y0 = static_cast<int>(cy);
    const int x1 = std::min(f.width - 1, x0 + 1);
    const int y1 = std::min(f.height - 1, y0 + 1);
    const float tx = cx - static_cast<float>(x0);
    const float ty = cy - static_cast<float>(y0);
    const float w00 = (1.0f - tx) * (1.0f - ty);
    const float w10 = tx * (1.0f - ty);
    const float w01 = (1.0f - tx) * ty;
    const float w11 = tx * ty;

    const int i00 = y0 * f.width + x0;
    const int i10 = y0 * f.width + x1;
    const int i01 = y1 * f.width + x0;
    const int i11 = y1 * f.width + x1;
    const uint8_t* rgb = f.rgb.data();

    out_r = rgb[i00 * 3] * w00 + rgb[i10 * 3] * w10 + rgb[i01 * 3] * w01 + rgb[i11 * 3] * w11;
    out_g = rgb[i00 * 3 + 1] * w00 + rgb[i10 * 3 + 1] * w10 + rgb[i01 * 3 + 1] * w01 + rgb[i11 * 3 + 1] * w11;
    out_b = rgb[i00 * 3 + 2] * w00 + rgb[i10 * 3 + 2] * w10 + rgb[i01 * 3 + 2] * w01 + rgb[i11 * 3 + 2] * w11;
    out_luma = f.luma[i00] * w00 + f.luma[i10] * w10 + f.luma[i01] * w01 + f.luma[i11] * w11;
}

inline uint16_t pack_rgb565(int r, int g, int b) {
    const uint16_t r5 = static_cast<uint16_t>((r >> 3) & 0x1F);
    const uint16_t g6 = static_cast<uint16_t>((g >> 2) & 0x3F);
    const uint16_t b5 = static_cast<uint16_t>((b >> 3) & 0x1F);
    return static_cast<uint16_t>((r5 << 11) | (g6 << 5) | b5);
}

} // namespace

extern "C" {

OPTICA_EXPORT JNIEXPORT jlong JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeCreateMfsrSession(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_mfsr_mutex);
    const long id = g_next_mfsr_id++;
    g_mfsr_sessions[id] = std::make_unique<MfsrSession>();
    return id;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativePushMfsrFrame(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject bitmap
) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 && info.format != ANDROID_BITMAP_FORMAT_RGB_565) {
        return JNI_FALSE;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return JNI_FALSE;
    }

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    RgbFrame frame;
    frame.width = w;
    frame.height = h;
    frame.rgb.resize(static_cast<size_t>(w) * h * 3);
    frame.luma.resize(static_cast<size_t>(w) * h);

    const uint8_t* src_base = static_cast<const uint8_t*>(pixels);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* dst_rgb = frame.rgb.data() + static_cast<size_t>(y) * w * 3;
            uint8_t* dst_l = frame.luma.data() + static_cast<size_t>(y) * w;
            if (info.format == ANDROID_BITMAP_FORMAT_RGBA_8888) {
                const uint8_t* row = src_base + y * info.stride;
                int x = 0;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
                const uint8x8_t wR = vdup_n_u8(77);
                const uint8x8_t wG = vdup_n_u8(150);
                const uint8x8_t wB = vdup_n_u8(29);
                for (; x + 8 <= w; x += 8) {
                    const uint8x8x4_t px = vld4_u8(row + x * 4);
                    uint8x8x3_t rgb_out;
                    rgb_out.val[0] = px.val[0];
                    rgb_out.val[1] = px.val[1];
                    rgb_out.val[2] = px.val[2];
                    vst3_u8(dst_rgb + x * 3, rgb_out);
                    uint16x8_t acc = vmull_u8(px.val[0], wR);
                    acc = vmlal_u8(acc, px.val[1], wG);
                    acc = vmlal_u8(acc, px.val[2], wB);
                    vst1_u8(dst_l + x, vshrn_n_u16(acc, 8));
                }
#endif
                for (; x < w; ++x) {
                    const int sp = x * 4;
                    const int dp = x * 3;
                    const uint8_t r = row[sp];
                    const uint8_t g = row[sp + 1];
                    const uint8_t b = row[sp + 2];
                    dst_rgb[dp] = r;
                    dst_rgb[dp + 1] = g;
                    dst_rgb[dp + 2] = b;
                    dst_l[x] = static_cast<uint8_t>((77 * r + 150 * g + 29 * b) >> 8);
                }
            } else {
                const uint16_t* row = reinterpret_cast<const uint16_t*>(src_base + y * info.stride);
                for (int x = 0; x < w; ++x) {
                    const uint16_t v = row[x];
                    const uint8_t r = static_cast<uint8_t>(((v >> 11) & 0x1F) * 255 / 31);
                    const uint8_t g = static_cast<uint8_t>(((v >> 5) & 0x3F) * 255 / 63);
                    const uint8_t b = static_cast<uint8_t>((v & 0x1F) * 255 / 31);
                    const int dp = x * 3;
                    dst_rgb[dp] = r;
                    dst_rgb[dp + 1] = g;
                    dst_rgb[dp + 2] = b;
                    dst_l[x] = static_cast<uint8_t>((77 * r + 150 * g + 29 * b) >> 8);
                }
            }
        }
    });

    AndroidBitmap_unlockPixels(env, bitmap);

    std::lock_guard<std::mutex> lock(g_mfsr_mutex);
    auto it = g_mfsr_sessions.find(handle);
    if (it == g_mfsr_sessions.end()) return JNI_FALSE;
    it->second->frames.push_back(std::move(frame));
    return JNI_TRUE;
}

namespace {

inline float mfsr_filmic_curve(float x, int scene_profile) {
    if (x <= 0.0f) return 0.0f;
    if (scene_profile == 9) {
        // Document crisp black-to-white legibility curve
        const float s = optica::clamp01((x - 0.015f) * 1.08f);
        return s * 0.72f + (s * s * (3.0f - 2.0f * s)) * 0.28f;
    }
    // Neutral middle-grey anchored asymptotic filmic curve (0.18 -> 0.185, zero washout)
    const float k = (scene_profile == 5) ? 2.85f : 2.65f;
    const float num = x * (k * x + 0.22f);
    const float den = x * (k * x + 0.28f) + 0.54f;
    return optica::clamp01(num / den);
}

inline void grade_mfsr_pixel(
    int& r,
    int& g,
    int& b,
    float ny,
    int scene_profile,
    const float* s2l,
    const uint8_t* l2s
) {
    if (scene_profile < 0) return;
    float lr = s2l[optica::clamp_u8(r)];
    float lg = s2l[optica::clamp_u8(g)];
    float lb = s2l[optica::clamp_u8(b)];
    float lum = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;

    if (scene_profile == 5) {
        // Sunset: organic warm horizon & highlight roll-off
        const float sky_w = 1.0f - optica::smoothstep(0.15f, 0.75f, ny);
        lr *= (1.0f + 0.065f * sky_w);
        lg *= (1.0f + 0.018f * sky_w);
        lb *= (1.0f - 0.045f * sky_w);
        lum = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;
    } else if (scene_profile == 8) {
        // Food warm midtone
        lr *= 1.028f;
        lg *= 1.012f;
        lb *= 0.982f;
        lum = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;
    }

    const float mapped_lum = mfsr_filmic_curve(lum, scene_profile);
    const float scale = mapped_lum / std::max(1e-5f, lum);
    float or_ = lr * scale;
    float og_ = lg * scale;
    float ob_ = lb * scale;

    const float sat_base = (scene_profile == 4 || scene_profile == 5 || scene_profile == 6) ? 0.96f : 0.94f;
    const float sat = sat_base * (1.0f - 0.24f * optica::smoothstep(0.64f, 1.0f, mapped_lum));
    or_ = optica::clamp01(mapped_lum + (or_ - mapped_lum) * sat);
    og_ = optica::clamp01(mapped_lum + (og_ - mapped_lum) * sat);
    ob_ = optica::clamp01(mapped_lum + (ob_ - mapped_lum) * sat);

    r = l2s[std::clamp(static_cast<int>(std::lround(or_ * 4095.0f)), 0, 4095)];
    g = l2s[std::clamp(static_cast<int>(std::lround(og_ * 4095.0f)), 0, 4095)];
    b = l2s[std::clamp(static_cast<int>(std::lround(ob_ * 4095.0f)), 0, 4095)];
}

} // namespace

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeExecuteMfsrWithProfile(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject out_bitmap,
    jint scene_profile
) {
    if (!out_bitmap) return JNI_FALSE;

    std::unique_ptr<MfsrSession> session;
    {
        std::lock_guard<std::mutex> lock(g_mfsr_mutex);
        auto it = g_mfsr_sessions.find(handle);
        if (it == g_mfsr_sessions.end()) return JNI_FALSE;
        session = std::move(it->second);
        g_mfsr_sessions.erase(it);
    }

    if (!session || session->frames.empty()) return JNI_FALSE;

    AndroidBitmapInfo out_info{};
    if (AndroidBitmap_getInfo(env, out_bitmap, &out_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (out_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 && out_info.format != ANDROID_BITMAP_FORMAT_RGB_565) {
        return JNI_FALSE;
    }

    void* out_pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, out_bitmap, &out_pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !out_pixels) {
        return JNI_FALSE;
    }

    const int dst_w = static_cast<int>(out_info.width);
    const int dst_h = static_cast<int>(out_info.height);

    // Pick sharpest frame matching primary dimensions
    const int src_w = session->frames[0].width;
    const int src_h = session->frames[0].height;
    std::vector<const RgbFrame*> valid;
    for (const auto& f : session->frames) {
        if (f.width == src_w && f.height == src_h) valid.push_back(&f);
    }

    if (valid.empty() || src_w < 8 || src_h < 8) {
        AndroidBitmap_unlockPixels(env, out_bitmap);
        return JNI_FALSE;
    }

    std::vector<double> sharp_energies(valid.size(), 0.0);
    int ref_idx = 0;
    double best_e = -1.0;
    for (size_t i = 0; i < valid.size(); ++i) {
        const double e = frame_sharpness_energy(*valid[i]);
        sharp_energies[i] = e;
        if (e > best_e) {
            best_e = e;
            ref_idx = static_cast<int>(i);
        }
    }
    const RgbFrame* ref = valid[ref_idx];

    // Adaptive tile size gives fine alignment grids on compact zoomed ID 5 crops (e.g. 176x140)
    // and ultra-fast alignment on 12-27 MP frames for 108 MP MFSR.
    const int tile_size = (std::min(src_w, src_h) < 320) ? 32 : 64;
    const int grid_w = std::max(1, (src_w + tile_size - 1) / tile_size);
    const int grid_h = std::max(1, (src_h + tile_size - 1) / tile_size);

    std::vector<int> alt_indices;
    std::vector<float> alt_sharp_weights;
    std::vector<std::vector<SubPixelShift>> alt_grids;
    for (int i = 0; i < static_cast<int>(valid.size()); ++i) {
        if (i == ref_idx) continue;
        int gdx = 0, gdy = 0;
        estimate_global_shift(*ref, *valid[i], gdx, gdy);
        std::vector<SubPixelShift> grid;
        compute_tile_alignment_grid(*ref, *valid[i], gdx, gdy, tile_size, grid_w, grid_h, grid);
        const float sw = (best_e > 1e-3)
            ? std::clamp(static_cast<float>(sharp_energies[i] / best_e), 0.45f, 1.0f)
            : 0.85f;
        alt_indices.push_back(i);
        alt_sharp_weights.push_back(sw);
        alt_grids.push_back(std::move(grid));
    }

    const float scale_x = static_cast<float>(src_w) / static_cast<float>(dst_w);
    const float scale_y = static_cast<float>(src_h) / static_cast<float>(dst_h);
    const float fine_gain = (scene_profile == 9 || scene_profile == 6) ? 0.84f : 0.68f;
    const float med_gain = (scene_profile == 9 || scene_profile == 6) ? 0.38f : 0.30f;
    const float* s2l = optica_srgb_to_linear_lut();
    const uint8_t* l2s = optica_linear_to_srgb_lut();

    // Stage 1 (GCam Sabre robust merge): lucky-frame reference + bilinear tile-shift interpolation
    // + shadow/edge-adaptive Cauchy/Wiener temporal fusion (zero ghosting, zero block seams)
    std::vector<uint8_t> fused_rgb(static_cast<size_t>(src_w) * src_h * 3);
    optica::parallel_for(0, src_h, [&](int sy0, int sy1) {
        for (int sy = sy0; sy < sy1; ++sy) {
            const float fgy = (static_cast<float>(sy) + 0.5f) / static_cast<float>(tile_size) - 0.5f;
            const int gy0 = std::clamp(static_cast<int>(std::floor(fgy)), 0, grid_h - 1);
            const int gy1 = std::min(grid_h - 1, gy0 + 1);
            const float ty = optica::clamp01(fgy - static_cast<float>(gy0));

            const uint8_t* r_rgb = ref->rgb.data() + static_cast<size_t>(sy) * src_w * 3;
            const uint8_t* r_luma = ref->luma.data() + static_cast<size_t>(sy) * src_w;
            const uint8_t* r_luma_u = ref->luma.data() + static_cast<size_t>(std::max(0, sy - 1)) * src_w;
            const uint8_t* r_luma_d = ref->luma.data() + static_cast<size_t>(std::min(src_h - 1, sy + 1)) * src_w;
            uint8_t* dst_r = fused_rgb.data() + static_cast<size_t>(sy) * src_w * 3;

            for (int sx = 0; sx < src_w; ++sx) {
                const int p = sx * 3;
                const float rl = static_cast<float>(r_luma[sx]);
                const int xl = std::max(0, sx - 1);
                const int xr = std::min(src_w - 1, sx + 1);
                const float local_grad = static_cast<float>(
                    std::abs(static_cast<int>(r_luma[xr]) - static_cast<int>(r_luma[xl])) +
                    std::abs(static_cast<int>(r_luma_d[sx]) - static_cast<int>(r_luma_u[sx]))
                );
                // Shadow-adaptive read noise + edge phase tolerance (Sabre robustness model)
                const float sigma = std::max(4.5f, 11.0f - 0.035f * rl) + 0.14f * local_grad;
                const float inv_scale = 1.0f / (1.8f * sigma);

                float acc_r = r_rgb[p] * 1.25f;
                float acc_g = r_rgb[p + 1] * 1.25f;
                float acc_b = r_rgb[p + 2] * 1.25f;
                float acc_w = 1.25f;

                if (!alt_indices.empty()) {
                    const float fgx = (static_cast<float>(sx) + 0.5f) / static_cast<float>(tile_size) - 0.5f;
                    const int gx0 = std::clamp(static_cast<int>(std::floor(fgx)), 0, grid_w - 1);
                    const int gx1 = std::min(grid_w - 1, gx0 + 1);
                    const float tx = optica::clamp01(fgx - static_cast<float>(gx0));

                    for (size_t k = 0; k < alt_indices.size(); ++k) {
                        const auto& g = alt_grids[k];
                        const SubPixelShift& s00 = g[gy0 * grid_w + gx0];
                        const SubPixelShift& s10 = g[gy0 * grid_w + gx1];
                        const SubPixelShift& s01 = g[gy1 * grid_w + gx0];
                        const SubPixelShift& s11 = g[gy1 * grid_w + gx1];
                        const float fdx = (s00.dx * (1.0f - tx) + s10.dx * tx) * (1.0f - ty) +
                            (s01.dx * (1.0f - tx) + s11.dx * tx) * ty;
                        const float fdy = (s00.dy * (1.0f - tx) + s10.dy * tx) * (1.0f - ty) +
                            (s01.dy * (1.0f - tx) + s11.dy * tx) * ty;

                        float ar, ag, ab, al;
                        sample_bilinear_rgb(
                            *valid[alt_indices[k]],
                            static_cast<float>(sx) + fdx,
                            static_cast<float>(sy) + fdy,
                            ar,
                            ag,
                            ab,
                            al
                        );
                        const float l_norm = std::abs(al - rl) * inv_scale;
                        const float c_rg = std::abs((ar - ag) - static_cast<float>(static_cast<int>(r_rgb[p]) - static_cast<int>(r_rgb[p + 1])));
                        const float c_bg = std::abs((ab - ag) - static_cast<float>(static_cast<int>(r_rgb[p + 2]) - static_cast<int>(r_rgb[p + 1])));
                        const float c_norm = (0.5f * (c_rg + c_bg)) * inv_scale;
                        const float r_joint = std::max(l_norm, c_norm * 1.15f) / 2.3f;
                        if (r_joint >= 1.0f) continue; // Hard zero reject for moving subjects & limbs
                        const float t = 1.0f - r_joint * r_joint;
                        const float w_m = (t * t) * alt_sharp_weights[k];
                        acc_r += ar * w_m;
                        acc_g += ag * w_m;
                        acc_b += ab * w_m;
                        acc_w += w_m;
                    }
                }
                const float inv = 1.0f / acc_w;
                dst_r[p] = optica::clamp_u8(static_cast<int>(std::lround(acc_r * inv)));
                dst_r[p + 1] = optica::clamp_u8(static_cast<int>(std::lround(acc_g * inv)));
                dst_r[p + 2] = optica::clamp_u8(static_cast<int>(std::lround(acc_b * inv)));
            }
        }
    });
    // Free source burst frames immediately to cut peak native heap during upscale
    session.reset();

    // Precompute horizontal Catmull-Rom indices and weights once for all output columns
    const int max_sx = src_w - 1;
    const int max_sy = src_h - 1;
    std::vector<int> sx_tbl(static_cast<size_t>(dst_w) * 4);
    std::vector<float> wx_tbl(static_cast<size_t>(dst_w) * 4);
    for (int ox = 0; ox < dst_w; ++ox) {
        const float fx = (ox + 0.5f) * scale_x - 0.5f;
        const int ix = static_cast<int>(std::floor(fx));
        const float tx = fx - static_cast<float>(ix);
        const int base = ox * 4;
        for (int i = 0; i < 4; ++i) {
            sx_tbl[base + i] = std::clamp(ix + i - 1, 0, max_sx) * 3;
            wx_tbl[base + i] = catmull_rom(tx - static_cast<float>(i - 1));
        }
    }

    // Strip-based reconstruction + edge-directed deconvolution + scene grading directly into destination bitmap
    constexpr int kStripH = 64;
    const int pad_rows = 2;
    uint8_t* dst_base = static_cast<uint8_t*>(out_pixels);

    for (int y_base = 0; y_base < dst_h; y_base += kStripH) {
        const int y_end = std::min(dst_h, y_base + kStripH);
        const int strip_y0 = std::max(0, y_base - pad_rows);
        const int strip_y1 = std::min(dst_h, y_end + pad_rows);
        const int sh = strip_y1 - strip_y0;
        std::vector<uint8_t> strip_rgb(static_cast<size_t>(dst_w) * sh * 3);

        // Pass 1: Fast precomputed-weight Catmull-Rom upscale from denoised multi-frame fused buffer
        optica::parallel_for(strip_y0, strip_y1, [&](int oy0, int oy1) {
            for (int oy = oy0; oy < oy1; ++oy) {
                const float fy = (oy + 0.5f) * scale_y - 0.5f;
                const int iy = static_cast<int>(std::floor(fy));
                const float ty = fy - static_cast<float>(iy);
                const float wy0 = catmull_rom(ty + 1.0f);
                const float wy1 = catmull_rom(ty);
                const float wy2 = catmull_rom(ty - 1.0f);
                const float wy3 = catmull_rom(ty - 2.0f);
                const uint8_t* row0 = fused_rgb.data() + static_cast<size_t>(std::clamp(iy - 1, 0, max_sy)) * src_w * 3;
                const uint8_t* row1 = fused_rgb.data() + static_cast<size_t>(std::clamp(iy, 0, max_sy)) * src_w * 3;
                const uint8_t* row2 = fused_rgb.data() + static_cast<size_t>(std::clamp(iy + 1, 0, max_sy)) * src_w * 3;
                const uint8_t* row3 = fused_rgb.data() + static_cast<size_t>(std::clamp(iy + 2, 0, max_sy)) * src_w * 3;
                uint8_t* srow = strip_rgb.data() + static_cast<size_t>(oy - strip_y0) * dst_w * 3;

                for (int ox = 0; ox < dst_w; ++ox) {
                    const int base = ox * 4;
                    const int p0 = sx_tbl[base];
                    const int p1 = sx_tbl[base + 1];
                    const int p2 = sx_tbl[base + 2];
                    const int p3 = sx_tbl[base + 3];
                    const float w0 = wx_tbl[base];
                    const float w1 = wx_tbl[base + 1];
                    const float w2 = wx_tbl[base + 2];
                    const float w3 = wx_tbl[base + 3];

                    const float r0 = row0[p0] * w0 + row0[p1] * w1 + row0[p2] * w2 + row0[p3] * w3;
                    const float r1 = row1[p0] * w0 + row1[p1] * w1 + row1[p2] * w2 + row1[p3] * w3;
                    const float r2 = row2[p0] * w0 + row2[p1] * w1 + row2[p2] * w2 + row2[p3] * w3;
                    const float r3 = row3[p0] * w0 + row3[p1] * w1 + row3[p2] * w2 + row3[p3] * w3;

                    const float g0 = row0[p0 + 1] * w0 + row0[p1 + 1] * w1 + row0[p2 + 1] * w2 + row0[p3 + 1] * w3;
                    const float g1 = row1[p0 + 1] * w0 + row1[p1 + 1] * w1 + row1[p2 + 1] * w2 + row1[p3 + 1] * w3;
                    const float g2 = row2[p0 + 1] * w0 + row2[p1 + 1] * w1 + row2[p2 + 1] * w2 + row2[p3 + 1] * w3;
                    const float g3 = row3[p0 + 1] * w0 + row3[p1 + 1] * w1 + row3[p2 + 1] * w2 + row3[p3 + 1] * w3;

                    const float b0 = row0[p0 + 2] * w0 + row0[p1 + 2] * w1 + row0[p2 + 2] * w2 + row0[p3 + 2] * w3;
                    const float b1 = row1[p0 + 2] * w0 + row1[p1 + 2] * w1 + row1[p2 + 2] * w2 + row1[p3 + 2] * w3;
                    const float b2 = row2[p0 + 2] * w0 + row2[p1 + 2] * w1 + row2[p2 + 2] * w2 + row2[p3 + 2] * w3;
                    const float b3 = row3[p0 + 2] * w0 + row3[p1 + 2] * w1 + row3[p2 + 2] * w2 + row3[p3 + 2] * w3;

                    const int p = ox * 3;
                    srow[p] = optica::clamp_u8(static_cast<int>(r0 * wy0 + r1 * wy1 + r2 * wy2 + r3 * wy3 + 0.5f));
                    srow[p + 1] = optica::clamp_u8(static_cast<int>(g0 * wy0 + g1 * wy1 + g2 * wy2 + g3 * wy3 + 0.5f));
                    srow[p + 2] = optica::clamp_u8(static_cast<int>(b0 * wy0 + b1 * wy1 + b2 * wy2 + b3 * wy3 + 0.5f));
                }
            }
        });

        // Pass 2: Dual-scale edge-directed deconvolution (1px fine + 2px medium) + optional AI scene grading
        optica::parallel_for(y_base, y_end, [&](int oy0, int oy1) {
            for (int oy = oy0; oy < oy1; ++oy) {
                const int ly = oy - strip_y0;
                const float ny = static_cast<float>(oy) / std::max(1, dst_h - 1);
                const uint8_t* r_cur = strip_rgb.data() + static_cast<size_t>(ly) * dst_w * 3;
                const uint8_t* r_up = strip_rgb.data() + static_cast<size_t>(std::max(0, ly - 1)) * dst_w * 3;
                const uint8_t* r_dn = strip_rgb.data() + static_cast<size_t>(std::min(sh - 1, ly + 1)) * dst_w * 3;
                const uint8_t* r_up2 = strip_rgb.data() + static_cast<size_t>(std::max(0, ly - 2)) * dst_w * 3;
                const uint8_t* r_dn2 = strip_rgb.data() + static_cast<size_t>(std::min(sh - 1, ly + 2)) * dst_w * 3;

                if (out_info.format == ANDROID_BITMAP_FORMAT_RGBA_8888) {
                    uint8_t* dst_row = dst_base + static_cast<size_t>(oy) * out_info.stride;
                    for (int ox = 0; ox < dst_w; ++ox) {
                        const int p = ox * 3;
                        const int pl = std::max(0, ox - 1) * 3;
                        const int pr = std::min(dst_w - 1, ox + 1) * 3;
                        const int pl2 = std::max(0, ox - 2) * 3;
                        const int pr2 = std::min(dst_w - 1, ox + 2) * 3;

                        int r = r_cur[p];
                        int g = r_cur[p + 1];
                        int b = r_cur[p + 2];

                        const float l_l = (77 * r_cur[pl] + 150 * r_cur[pl + 1] + 29 * r_cur[pl + 2]) / 256.0f;
                        const float l_r = (77 * r_cur[pr] + 150 * r_cur[pr + 1] + 29 * r_cur[pr + 2]) / 256.0f;
                        const float l_u = (77 * r_up[p] + 150 * r_up[p + 1] + 29 * r_up[p + 2]) / 256.0f;
                        const float l_d = (77 * r_dn[p] + 150 * r_dn[p + 1] + 29 * r_dn[p + 2]) / 256.0f;
                        const float avg_l1 = (l_l + l_r + l_u + l_d) * 0.25f;
                        const float avg_l2 = (
                            (77 * r_cur[pl2] + 150 * r_cur[pl2 + 1] + 29 * r_cur[pl2 + 2]) +
                            (77 * r_cur[pr2] + 150 * r_cur[pr2 + 1] + 29 * r_cur[pr2 + 2]) +
                            (77 * r_up2[p] + 150 * r_up2[p + 1] + 29 * r_up2[p + 2]) +
                            (77 * r_dn2[p] + 150 * r_dn2[p + 1] + 29 * r_dn2[p + 2])
                        ) / (4.0f * 256.0f);
                        const float cur_l = (77 * r + 150 * g + 29 * b) / 256.0f;
                        const float coring = (cur_l < 44.0f) ? 4.4f : 2.1f;
                        const float hf1 = cur_l - avg_l1;
                        const float hf2 = cur_l - avg_l2;
                        const float edge_e = std::max(std::abs(hf1), std::abs(hf2));
                        if (edge_e > coring) {
                            const float mask = std::clamp((edge_e - coring) / 10.0f, 0.0f, 1.0f);
                            const float raw_boost = (hf1 * fine_gain + hf2 * med_gain) * mask;
                            // Overshoot clamp eliminates ringing halos on crisp high-contrast edges
                            const float local_min = std::min({cur_l, l_l, l_r, l_u, l_d});
                            const float local_max = std::max({cur_l, l_l, l_r, l_u, l_d});
                            const float clamped_l = std::clamp(cur_l + raw_boost, local_min - 2.0f, local_max + 2.0f);
                            const float boost = std::clamp(clamped_l - cur_l, -22.0f, 22.0f);
                            r = static_cast<int>(std::lround(r + boost));
                            g = static_cast<int>(std::lround(g + boost));
                            b = static_cast<int>(std::lround(b + boost));
                        }
                        if (scene_profile >= 0) {
                            grade_mfsr_pixel(r, g, b, ny, scene_profile, s2l, l2s);
                        }

                        const int dp = ox * 4;
                        dst_row[dp] = optica::clamp_u8(r);
                        dst_row[dp + 1] = optica::clamp_u8(g);
                        dst_row[dp + 2] = optica::clamp_u8(b);
                        dst_row[dp + 3] = 255;
                    }
                } else {
                    uint16_t* dst_row = reinterpret_cast<uint16_t*>(
                        dst_base + static_cast<size_t>(oy) * out_info.stride
                    );
                    for (int ox = 0; ox < dst_w; ++ox) {
                        const int p = ox * 3;
                        const int pl = std::max(0, ox - 1) * 3;
                        const int pr = std::min(dst_w - 1, ox + 1) * 3;
                        const int pl2 = std::max(0, ox - 2) * 3;
                        const int pr2 = std::min(dst_w - 1, ox + 2) * 3;

                        int r = r_cur[p];
                        int g = r_cur[p + 1];
                        int b = r_cur[p + 2];

                        const float l_l = (77 * r_cur[pl] + 150 * r_cur[pl + 1] + 29 * r_cur[pl + 2]) / 256.0f;
                        const float l_r = (77 * r_cur[pr] + 150 * r_cur[pr + 1] + 29 * r_cur[pr + 2]) / 256.0f;
                        const float l_u = (77 * r_up[p] + 150 * r_up[p + 1] + 29 * r_up[p + 2]) / 256.0f;
                        const float l_d = (77 * r_dn[p] + 150 * r_dn[p + 1] + 29 * r_dn[p + 2]) / 256.0f;
                        const float avg_l1 = (l_l + l_r + l_u + l_d) * 0.25f;
                        const float avg_l2 = (
                            (77 * r_cur[pl2] + 150 * r_cur[pl2 + 1] + 29 * r_cur[pl2 + 2]) +
                            (77 * r_cur[pr2] + 150 * r_cur[pr2 + 1] + 29 * r_cur[pr2 + 2]) +
                            (77 * r_up2[p] + 150 * r_up2[p + 1] + 29 * r_up2[p + 2]) +
                            (77 * r_dn2[p] + 150 * r_dn2[p + 1] + 29 * r_dn2[p + 2])
                        ) / (4.0f * 256.0f);
                        const float cur_l = (77 * r + 150 * g + 29 * b) / 256.0f;
                        const float coring = (cur_l < 44.0f) ? 4.4f : 2.1f;
                        const float hf1 = cur_l - avg_l1;
                        const float hf2 = cur_l - avg_l2;
                        const float edge_e = std::max(std::abs(hf1), std::abs(hf2));
                        if (edge_e > coring) {
                            const float mask = std::clamp((edge_e - coring) / 10.0f, 0.0f, 1.0f);
                            const float raw_boost = (hf1 * fine_gain + hf2 * med_gain) * mask;
                            const float local_min = std::min({cur_l, l_l, l_r, l_u, l_d});
                            const float local_max = std::max({cur_l, l_l, l_r, l_u, l_d});
                            const float clamped_l = std::clamp(cur_l + raw_boost, local_min - 2.0f, local_max + 2.0f);
                            const float boost = std::clamp(clamped_l - cur_l, -22.0f, 22.0f);
                            r = static_cast<int>(std::lround(r + boost));
                            g = static_cast<int>(std::lround(g + boost));
                            b = static_cast<int>(std::lround(b + boost));
                        }
                        if (scene_profile >= 0) {
                            grade_mfsr_pixel(r, g, b, ny, scene_profile, s2l, l2s);
                        }
                        dst_row[ox] = pack_rgb565(
                            optica::clamp_u8(r),
                            optica::clamp_u8(g),
                            optica::clamp_u8(b)
                        );
                    }
                }
            }
        });
    }

    AndroidBitmap_unlockPixels(env, out_bitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeExecuteMfsr(
    JNIEnv* env,
    jobject thiz,
    jlong handle,
    jobject out_bitmap
) {
    return Java_com_example_camera_OpticaNativeEngine_nativeExecuteMfsrWithProfile(
        env,
        thiz,
        handle,
        out_bitmap,
        -1
    );
}

OPTICA_EXPORT JNIEXPORT void JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeReleaseMfsrSession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    std::lock_guard<std::mutex> lock(g_mfsr_mutex);
    g_mfsr_sessions.erase(handle);
}

} // extern "C"
