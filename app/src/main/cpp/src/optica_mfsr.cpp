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

    const int max_s = std::clamp(32 / step, 2, 10);
    const int mx = std::max(max_s + 2, cw / 6);
    const int my = std::max(max_s + 2, ch / 6);

    int best_cx = 0, best_cy = 0;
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

    const int base_dx = best_cx * step;
    const int base_dy = best_cy * step;
    const int fr = std::clamp(step / 2 + 2, 2, 5);
    const int fmx = std::max(std::abs(base_dx) + fr + 4, w / 4);
    const int fmy = std::max(std::abs(base_dy) + fr + 4, h / 4);

    int best_dx = base_dx, best_dy = base_dy;
    double best_fsad = 1e18;
    for (int dy = base_dy - fr; dy <= base_dy + fr; ++dy) {
        for (int dx = base_dx - fr; dx <= base_dx + fr; ++dx) {
            double sad = 0.0;
            int cnt = 0;
            for (int y = fmy; y < h - fmy; y += 4) {
                for (int x = fmx; x < w - fmx; x += 4) {
                    sad += std::abs(static_cast<int>(alt.luma[(y + dy) * w + (x + dx)]) -
                                    static_cast<int>(ref.luma[y * w + x]));
                    ++cnt;
                }
            }
            const double avg = sad / std::max(1, cnt);
            if (avg < best_fsad) {
                best_fsad = avg;
                best_dx = dx;
                best_dy = dy;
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
                            for (int x = x_start; x < x_end; x += 2) {
                                const int sx = x + dx;
                                if (sx < 0 || sx >= w) continue;
                                sad += std::abs(static_cast<int>(arow[sx]) - static_cast<int>(rrow[x]));
                                ++cnt;
                            }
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

void sample_bicubic_rgb(
    const RgbFrame& f,
    float fx,
    float fy,
    float& out_r,
    float& out_g,
    float& out_b,
    float& out_luma
) {
    const int ix = static_cast<int>(std::floor(fx));
    const int iy = static_cast<int>(std::floor(fy));
    const float tx = fx - ix;
    const float ty = fy - iy;
    const int max_x = f.width - 1;
    const int max_y = f.height - 1;

    float wx[4], wy[4];
    for (int i = 0; i < 4; ++i) {
        wx[i] = catmull_rom(tx - (i - 1));
        wy[i] = catmull_rom(ty - (i - 1));
    }

    float r = 0.0f, g = 0.0f, b = 0.0f, l = 0.0f;
    for (int j = 0; j < 4; ++j) {
        const int sy = std::clamp(iy + j - 1, 0, max_y);
        const uint8_t* rgb_row = f.rgb.data() + static_cast<size_t>(sy) * f.width * 3;
        const uint8_t* l_row = f.luma.data() + sy * f.width;
        const float wj = wy[j];
        for (int i = 0; i < 4; ++i) {
            const int sx = std::clamp(ix + i - 1, 0, max_x);
            const float w = wx[i] * wj;
            const int p = sx * 3;
            r += rgb_row[p] * w;
            g += rgb_row[p + 1] * w;
            b += rgb_row[p + 2] * w;
            l += l_row[sx] * w;
        }
    }
    out_r = std::clamp(r, 0.0f, 255.0f);
    out_g = std::clamp(g, 0.0f, 255.0f);
    out_b = std::clamp(b, 0.0f, 255.0f);
    out_luma = std::clamp(l, 0.0f, 255.0f);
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
                for (int x = 0; x < w; ++x) {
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

    int ref_idx = 0;
    double best_e = -1.0;
    for (size_t i = 0; i < valid.size(); ++i) {
        const double e = frame_sharpness_energy(*valid[i]);
        if (e > best_e) {
            best_e = e;
            ref_idx = static_cast<int>(i);
        }
    }
    const RgbFrame* ref = valid[ref_idx];

    // Precompute tighter local tile sub-pixel alignment grids for sharper micro-detail registration
    constexpr int kTileSize = 64;
    const int grid_w = (src_w + kTileSize - 1) / kTileSize;
    const int grid_h = (src_h + kTileSize - 1) / kTileSize;

    std::vector<int> alt_indices;
    std::vector<std::vector<SubPixelShift>> alt_grids;
    for (int i = 0; i < static_cast<int>(valid.size()); ++i) {
        if (i == ref_idx) continue;
        int gdx = 0, gdy = 0;
        estimate_global_shift(*ref, *valid[i], gdx, gdy);
        std::vector<SubPixelShift> grid;
        compute_tile_alignment_grid(*ref, *valid[i], gdx, gdy, kTileSize, grid_w, grid_h, grid);
        alt_indices.push_back(i);
        alt_grids.push_back(std::move(grid));
    }

    const float scale_x = static_cast<float>(src_w) / static_cast<float>(dst_w);
    const float scale_y = static_cast<float>(src_h) / static_cast<float>(dst_h);
    const float fine_gain = (scene_profile == 9 || scene_profile == 6) ? 0.86f : 0.72f;
    const float med_gain = (scene_profile == 9 || scene_profile == 6) ? 0.42f : 0.34f;
    const float* s2l = optica_srgb_to_linear_lut();
    const uint8_t* l2s = optica_linear_to_srgb_lut();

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

        // Pass 1: Multi-frame sub-pixel Catmull-Rom super-resolution drizzle merge
        optica::parallel_for(strip_y0, strip_y1, [&](int oy0, int oy1) {
            for (int oy = oy0; oy < oy1; ++oy) {
                const float fy = (oy + 0.5f) * scale_y - 0.5f;
                const int gy = std::clamp(static_cast<int>(fy) / kTileSize, 0, grid_h - 1);
                uint8_t* srow = strip_rgb.data() + static_cast<size_t>(oy - strip_y0) * dst_w * 3;

                for (int ox = 0; ox < dst_w; ++ox) {
                    const float fx = (ox + 0.5f) * scale_x - 0.5f;
                    const int gx = std::clamp(static_cast<int>(fx) / kTileSize, 0, grid_w - 1);
                    const int tile_idx = gy * grid_w + gx;

                    float rr, rg, rb, rl;
                    sample_bicubic_rgb(*ref, fx, fy, rr, rg, rb, rl);

                    float acc_r = rr * 1.15f;
                    float acc_g = rg * 1.15f;
                    float acc_b = rb * 1.15f;
                    float acc_w = 1.15f;

                    for (size_t k = 0; k < alt_indices.size(); ++k) {
                        const SubPixelShift& sh_uv = alt_grids[k][tile_idx];
                        float ar, ag, ab, al;
                        sample_bicubic_rgb(
                            *valid[alt_indices[k]],
                            fx + sh_uv.dx,
                            fy + sh_uv.dy,
                            ar,
                            ag,
                            ab,
                            al
                        );
                        const float diff = std::abs(al - rl);
                        if (diff < 28.0f) {
                            const float w_m = diff <= 10.0f ? 1.0f : (28.0f - diff) / 18.0f;
                            acc_r += ar * w_m;
                            acc_g += ag * w_m;
                            acc_b += ab * w_m;
                            acc_w += w_m;
                        }
                    }

                    const float inv = 1.0f / acc_w;
                    const int p = ox * 3;
                    srow[p] = optica::clamp_u8(static_cast<int>(std::lround(acc_r * inv)));
                    srow[p + 1] = optica::clamp_u8(static_cast<int>(std::lround(acc_g * inv)));
                    srow[p + 2] = optica::clamp_u8(static_cast<int>(std::lround(acc_b * inv)));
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

                        const float avg_l1 = (
                            (77 * r_cur[pl] + 150 * r_cur[pl + 1] + 29 * r_cur[pl + 2]) +
                            (77 * r_cur[pr] + 150 * r_cur[pr + 1] + 29 * r_cur[pr + 2]) +
                            (77 * r_up[p] + 150 * r_up[p + 1] + 29 * r_up[p + 2]) +
                            (77 * r_dn[p] + 150 * r_dn[p + 1] + 29 * r_dn[p + 2])
                        ) / (4.0f * 256.0f);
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
                            const float boost = std::clamp((hf1 * fine_gain + hf2 * med_gain) * mask, -26.0f, 26.0f);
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

                        const float avg_l1 = (
                            (77 * r_cur[pl] + 150 * r_cur[pl + 1] + 29 * r_cur[pl + 2]) +
                            (77 * r_cur[pr] + 150 * r_cur[pr + 1] + 29 * r_cur[pr + 2]) +
                            (77 * r_up[p] + 150 * r_up[p + 1] + 29 * r_up[p + 2]) +
                            (77 * r_dn[p] + 150 * r_dn[p + 1] + 29 * r_dn[p + 2])
                        ) / (4.0f * 256.0f);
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
                            const float boost = std::clamp((hf1 * fine_gain + hf2 * med_gain) * mask, -26.0f, 26.0f);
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
