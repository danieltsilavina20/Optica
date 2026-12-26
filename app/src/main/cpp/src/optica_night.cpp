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

struct NightFrame {
    int width = 0;
    int height = 0;
    std::vector<uint8_t> rgba;
    std::vector<float> luma;
};

struct NightSession {
    std::vector<NightFrame> frames;
};

std::mutex g_night_mutex;
long g_next_night_id = 1;
std::unordered_map<long, std::unique_ptr<NightSession>> g_night_sessions;

double night_sharpness(const NightFrame& f) {
    const int w = f.width, h = f.height;
    const int x0 = w / 4, x1 = (w * 3) / 4;
    const int y0 = h / 4, y1 = (h * 3) / 4;
    double sum = 0.0;
    for (int y = y0; y < y1; y += 2) {
        const float* row = f.luma.data() + y * w;
        const float* up = f.luma.data() + (y - 1) * w;
        const float* dn = f.luma.data() + (y + 1) * w;
        for (int x = x0; x < x1; x += 2) {
            sum += std::abs(row[x + 1] - row[x - 1]) + std::abs(dn[x] - up[x]);
        }
    }
    return sum;
}

float mean_luma(const NightFrame& f) {
    double s = 0.0;
    int c = 0;
    for (size_t i = 0; i < f.luma.size(); i += 8) {
        s += f.luma[i];
        ++c;
    }
    return static_cast<float>(s / std::max(1, c));
}

void estimate_coarse_translation(
    const NightFrame& ref,
    const NightFrame& alt,
    int& out_dx,
    int& out_dy
) {
    const int w = ref.width, h = ref.height;
    const int step = std::max(1, w / 180);
    const int cw = std::max(16, w / step);
    const int ch = std::max(16, h / step);

    std::vector<float> rc(cw * ch), ac(cw * ch);
    float rmean = 0.0f, amean = 0.0f;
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
    rmean /= static_cast<float>(cw * ch);
    amean /= static_cast<float>(cw * ch);
    for (int i = 0; i < cw * ch; ++i) {
        rc[i] -= rmean;
        ac[i] -= amean;
    }

    const int max_s = std::clamp(56 / step, 3, 14);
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
    out_dx = best_cx * step;
    out_dy = best_cy * step;
}

struct TileVec {
    int dx = 0;
    int dy = 0;
};

void align_local_tiles(
    const NightFrame& ref,
    const NightFrame& alt,
    int base_dx,
    int base_dy,
    float gain_ratio,
    int tile_size,
    int grid_w,
    int grid_h,
    std::vector<TileVec>& grid
) {
    grid.resize(static_cast<size_t>(grid_w) * grid_h);
    const int w = ref.width, h = ref.height;
    const int r = 5;

    optica::parallel_for(0, grid_h, [&](int gy0, int gy1) {
        for (int gy = gy0; gy < gy1; ++gy) {
            const int ys = gy * tile_size;
            const int ye = std::min(h, ys + tile_size);
            for (int gx = 0; gx < grid_w; ++gx) {
                const int xs = gx * tile_size;
                const int xe = std::min(w, xs + tile_size);
                int bdx = base_dx, bdy = base_dy;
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
                                sad += std::abs(alt.luma[sy * w + sx] * gain_ratio - ref.luma[y * w + x]);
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

void edge_preserving_5x5_shadow_denoise(
    std::vector<uint8_t>& rgba,
    int w,
    int h
) {
    if (w < 12 || h < 12) return;
    const std::vector<uint8_t> src = rgba;

    optica::parallel_for(2, h - 2, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            for (int x = 2; x < w - 2; ++x) {
                const int idx = (y * w + x) * 4;
                const int cr = src[idx], cg = src[idx + 1], cb = src[idx + 2];
                const int cluma = (77 * cr + 150 * cg + 29 * cb) >> 8;
                if (cluma > 165) continue;

                const int thresh = (cluma < 50) ? 28 : 19;
                int sr = cr * 3, sg = cg * 3, sb = cb * 3, sw = 3;

                for (int ky = -2; ky <= 2; ++ky) {
                    const int row_off = (y + ky) * w;
                    for (int kx = -2; kx <= 2; ++kx) {
                        if (kx == 0 && ky == 0) continue;
                        const int nidx = (row_off + x + kx) * 4;
                        const int nr = src[nidx], ng = src[nidx + 1], nb = src[nidx + 2];
                        const int nluma = (77 * nr + 150 * ng + 29 * nb) >> 8;
                        const int diff = std::abs(nluma - cluma);
                        if (diff <= thresh) {
                            const int w_pix = (std::abs(kx) <= 1 && std::abs(ky) <= 1) ? 2 : 1;
                            sr += nr * w_pix;
                            sg += ng * w_pix;
                            sb += nb * w_pix;
                            sw += w_pix;
                        }
                    }
                }

                const float str = std::clamp((165.0f - cluma) / 140.0f, 0.18f, 0.88f);
                const float inv = 1.0f / static_cast<float>(sw);
                rgba[idx] = optica::clamp_u8(static_cast<int>(std::lround(cr + (sr * inv - cr) * str)));
                rgba[idx + 1] = optica::clamp_u8(static_cast<int>(std::lround(cg + (sg * inv - cg) * str)));
                rgba[idx + 2] = optica::clamp_u8(static_cast<int>(std::lround(cb + (sb * inv - cb) * str)));
            }
        }
    });
}

} // namespace

extern "C" {

OPTICA_EXPORT JNIEXPORT jlong JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeCreateNightSession(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_night_mutex);
    const long id = g_next_night_id++;
    g_night_sessions[id] = std::make_unique<NightSession>();
    return id;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativePushNightFrame(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject bitmap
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
    NightFrame frame;
    frame.width = w;
    frame.height = h;
    frame.rgba.resize(static_cast<size_t>(w) * h * 4);
    frame.luma.resize(static_cast<size_t>(w) * h);

    const uint8_t* src = static_cast<const uint8_t*>(pixels);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* srow = src + y * info.stride;
            uint8_t* drow = frame.rgba.data() + static_cast<size_t>(y) * w * 4;
            float* lrow = frame.luma.data() + y * w;
            std::copy(srow, srow + w * 4, drow);
            int x = 0;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
            const uint8x8_t wR = vdup_n_u8(77);
            const uint8x8_t wG = vdup_n_u8(150);
            const uint8x8_t wB = vdup_n_u8(29);
            const float inv256 = 1.0f / 256.0f;
            for (; x + 8 <= w; x += 8) {
                const uint8x8x4_t px = vld4_u8(srow + x * 4);
                uint16x8_t acc = vmull_u8(px.val[0], wR);
                acc = vmlal_u8(acc, px.val[1], wG);
                acc = vmlal_u8(acc, px.val[2], wB);
                const float32x4_t lo = vmulq_n_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(acc))), inv256);
                const float32x4_t hi = vmulq_n_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(acc))), inv256);
                vst1q_f32(lrow + x, lo);
                vst1q_f32(lrow + x + 4, hi);
            }
#endif
            for (; x < w; ++x) {
                const int p = x * 4;
                lrow[x] = (77.0f * srow[p] + 150.0f * srow[p + 1] + 29.0f * srow[p + 2]) / 256.0f;
            }
        }
    });

    AndroidBitmap_unlockPixels(env, bitmap);

    std::lock_guard<std::mutex> lock(g_night_mutex);
    auto it = g_night_sessions.find(handle);
    if (it == g_night_sessions.end()) return JNI_FALSE;
    it->second->frames.push_back(std::move(frame));
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeExecuteNightMerge(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject out_bitmap
) {
    if (!out_bitmap) return JNI_FALSE;

    std::unique_ptr<NightSession> session;
    {
        std::lock_guard<std::mutex> lock(g_night_mutex);
        auto it = g_night_sessions.find(handle);
        if (it == g_night_sessions.end()) return JNI_FALSE;
        session = std::move(it->second);
        g_night_sessions.erase(it);
    }
    if (!session || session->frames.empty()) return JNI_FALSE;

    AndroidBitmapInfo out_info{};
    if (AndroidBitmap_getInfo(env, out_bitmap, &out_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (out_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    const int w = session->frames[0].width;
    const int h = session->frames[0].height;
    if (static_cast<int>(out_info.width) != w || static_cast<int>(out_info.height) != h) return JNI_FALSE;

    std::vector<const NightFrame*> valid;
    for (const auto& f : session->frames) {
        if (f.width == w && f.height == h) valid.push_back(&f);
    }

    int ref_idx = 0;
    double best_e = -1.0;
    for (size_t i = 0; i < valid.size(); ++i) {
        const double e = night_sharpness(*valid[i]);
        if (e > best_e) {
            best_e = e;
            ref_idx = static_cast<int>(i);
        }
    }
    const NightFrame* ref = valid[ref_idx];
    const float ref_mean = std::max(8.0f, mean_luma(*ref));

    constexpr int kTileSize = 80;
    const int grid_w = (w + kTileSize - 1) / kTileSize;
    const int grid_h = (h + kTileSize - 1) / kTileSize;

    std::vector<int> alt_indices;
    std::vector<float> alt_gains;
    std::vector<std::vector<TileVec>> alt_grids;
    for (int i = 0; i < static_cast<int>(valid.size()); ++i) {
        if (i == ref_idx) continue;
        int gdx = 0, gdy = 0;
        estimate_coarse_translation(*ref, *valid[i], gdx, gdy);
        const float gain = std::clamp(ref_mean / std::max(8.0f, mean_luma(*valid[i])), 0.45f, 2.2f);
        std::vector<TileVec> grid;
        align_local_tiles(*ref, *valid[i], gdx, gdy, gain, kTileSize, grid_w, grid_h, grid);
        alt_indices.push_back(i);
        alt_gains.push_back(gain);
        alt_grids.push_back(std::move(grid));
    }

    std::vector<uint8_t> merged(static_cast<size_t>(w) * h * 4);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int gy = std::clamp(y / kTileSize, 0, grid_h - 1);
            for (int x = 0; x < w; ++x) {
                const int idx = y * w + x;
                const int p = idx * 4;
                const float rl = ref->luma[idx];
                float acc_r = ref->rgba[p];
                float acc_g = ref->rgba[p + 1];
                float acc_b = ref->rgba[p + 2];
                float acc_w = 1.0f;

                const int gx = std::clamp(x / kTileSize, 0, grid_w - 1);
                const int tidx = gy * grid_w + gx;

                for (size_t k = 0; k < alt_indices.size(); ++k) {
                    const TileVec& tv = alt_grids[k][tidx];
                    const int sx = x + tv.dx;
                    const int sy = y + tv.dy;
                    if (sx < 0 || sx >= w || sy < 0 || sy >= h) continue;
                    const int sidx = sy * w + sx;
                    const NightFrame* alt = valid[alt_indices[k]];
                    const float gain = alt_gains[k];
                    const float diff = std::abs(alt->luma[sidx] * gain - rl);
                    if (diff >= 30.0f) continue;
                    float w_m = (diff <= 11.0f) ? 1.0f : (30.0f - diff) / 19.0f;
                    if (rl > 205.0f && gain < 0.95f) w_m *= 0.2f;

                    const int ap = sidx * 4;
                    acc_r += std::clamp(alt->rgba[ap] * gain, 0.0f, 255.0f) * w_m;
                    acc_g += std::clamp(alt->rgba[ap + 1] * gain, 0.0f, 255.0f) * w_m;
                    acc_b += std::clamp(alt->rgba[ap + 2] * gain, 0.0f, 255.0f) * w_m;
                    acc_w += w_m;
                }

                const float inv = 1.0f / acc_w;
                merged[p] = optica::clamp_u8(static_cast<int>(std::lround(acc_r * inv)));
                merged[p + 1] = optica::clamp_u8(static_cast<int>(std::lround(acc_g * inv)));
                merged[p + 2] = optica::clamp_u8(static_cast<int>(std::lround(acc_b * inv)));
                merged[p + 3] = 255;
            }
        }
    });

    edge_preserving_5x5_shadow_denoise(merged, w, h);

    // Clean noise-floor-anchored shadow lift tone curve
    uint8_t lut[256];
    for (int i = 0; i < 256; ++i) {
        const double norm = static_cast<double>(i) / 255.0;
        const double lifted = (norm < 0.028)
            ? (norm * 0.92)
            : std::clamp(0.02576 + std::pow((norm - 0.028) / 0.972, 0.84) * 0.97424, 0.0, 1.0);
        lut[i] = optica::clamp_u8(static_cast<int>(std::lround(lifted * 255.0)));
    }
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* row = merged.data() + static_cast<size_t>(y) * w * 4;
            for (int x = 0; x < w; ++x) {
                const int p = x * 4;
                row[p] = lut[row[p]];
                row[p + 1] = lut[row[p + 1]];
                row[p + 2] = lut[row[p + 2]];
            }
        }
    });

    optica_detail_enhance_rgba(merged.data(), w, h, w * 4, 0.28f, 0.45f);

    void* out_pix = nullptr;
    if (AndroidBitmap_lockPixels(env, out_bitmap, &out_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !out_pix) {
        return JNI_FALSE;
    }
    uint8_t* dst_base = static_cast<uint8_t*>(out_pix);
    for (int y = 0; y < h; ++y) {
        const uint8_t* srow = merged.data() + static_cast<size_t>(y) * w * 4;
        uint8_t* drow = dst_base + y * out_info.stride;
        std::copy(srow, srow + w * 4, drow);
    }
    AndroidBitmap_unlockPixels(env, out_bitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT void JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeReleaseNightSession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    std::lock_guard<std::mutex> lock(g_night_mutex);
    g_night_sessions.erase(handle);
}

} // extern "C"
