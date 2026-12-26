#include "optica_core.h"

#include <algorithm>
#include <android/bitmap.h>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <utility>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

namespace {

struct HdrProFrame {
    int width = 0;
    int height = 0;
    float ev = 0.0f;
    std::vector<uint8_t> rgba;
    std::vector<uint8_t> luma;
};

struct HdrProSession {
    std::vector<HdrProFrame> frames;
};

inline float hdr_filmic(float x) {
    if (x <= 0.0f) return 0.0f;
    // Black-point toe anchor kills lifted milky indoor haze while preserving deep shadow detail.
    const float toe = 1.0f - 0.14f * (1.0f - optica::smoothstep(0.0f, 0.10f, x));
    const float y = x * toe;
    // C1-smooth white-preserving rational shoulder starting at 0.62 linear keeps highlight texture.
    if (y <= 0.62f) return y;
    const float over = y - 0.62f;
    return optica::clamp01(0.62f + 0.38f * (over / (over + 0.38f)));
}

std::pair<int, int> estimate_global_shift(const HdrProFrame& ref, const HdrProFrame& alt) {
    const int w = ref.width;
    const int h = ref.height;
    const int step = std::max(2, w / 160);
    const int cw = std::max(16, w / step);
    const int ch = std::max(16, h / step);

    std::vector<float> rc(cw * ch), ac(cw * ch);
    double r_sum = 0.0, a_sum = 0.0;
    for (int cy = 0; cy < ch; ++cy) {
        const int sy = std::min(h - 1, cy * step);
        for (int cx = 0; cx < cw; ++cx) {
            const int sx = std::min(w - 1, cx * step);
            const float rv = ref.luma[sy * w + sx];
            const float av = alt.luma[sy * w + sx];
            rc[cy * cw + cx] = rv;
            ac[cy * cw + cx] = av;
            r_sum += rv;
            a_sum += av;
        }
    }
    const float inv = 1.0f / static_cast<float>(cw * ch);
    const float rm = static_cast<float>(r_sum) * inv;
    const float am = static_cast<float>(a_sum) * inv;
    const float norm_gain = std::clamp(rm / std::max(6.0f, am), 0.25f, 4.0f);
    for (int i = 0; i < cw * ch; ++i) {
        rc[i] -= rm;
        ac[i] = (ac[i] - am) * norm_gain;
    }

    const int max_shift = std::clamp(40 / step, 3, 10);
    const int mx = std::max(max_shift + 2, cw / 6);
    const int my = std::max(max_shift + 2, ch / 6);
    int best_dx = 0, best_dy = 0;
    float best_sad = 1e30f;

    for (int dy = -max_shift; dy <= max_shift; ++dy) {
        for (int dx = -max_shift; dx <= max_shift; ++dx) {
            float sad = 0.0f;
            int cnt = 0;
            for (int cy = my; cy < ch - my; ++cy) {
                const int r_off = cy * cw;
                const int a_off = (cy + dy) * cw;
                for (int cx = mx; cx < cw - mx; ++cx) {
                    sad += std::abs(ac[a_off + cx + dx] - rc[r_off + cx]);
                    cnt++;
                }
            }
            const float avg = sad / std::max(1, cnt);
            if (avg < best_sad) {
                best_sad = avg;
                best_dx = dx;
                best_dy = dy;
            }
        }
    }
    return {best_dx * step, best_dy * step};
}

float empirical_gain(const HdrProFrame& ref, const HdrProFrame& alt) {
    const float* s2l = optica_srgb_to_linear_lut();
    double sr = 0.0, sa = 0.0;
    int cnt = 0;
    const int n = ref.width * ref.height;
    for (int i = 0; i < n; i += 16) {
        const int rl = ref.luma[i];
        const int al = alt.luma[i];
        if (rl >= 24 && rl <= 216 && al >= 16 && al <= 228) {
            sr += s2l[rl];
            sa += s2l[al];
            cnt++;
        }
    }
    if (cnt >= 64 && sa > 0.25) {
        return std::clamp(static_cast<float>(sr / sa), 0.18f, 6.0f);
    }
    if (std::abs(alt.ev) > 0.05f) {
        return std::clamp(std::pow(2.0f, -alt.ev), 0.18f, 6.0f);
    }
    return 1.0f;
}

struct HdrProTileVec {
    int dx = 0;
    int dy = 0;
};

void align_local_tiles(
    const HdrProFrame& ref,
    const HdrProFrame& alt,
    int base_dx,
    int base_dy,
    float srgb_gain,
    int tile_size,
    int grid_w,
    int grid_h,
    std::vector<HdrProTileVec>& out_grid
) {
    out_grid.resize(static_cast<size_t>(grid_w) * grid_h);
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
                                if (rl > 244.0f || al > 246.0f) continue;
                                sad += std::abs(al * srgb_gain - rl);
                                ++cnt;
                            }
                        }
                        if (cnt > 12) {
                            const double avg = sad / static_cast<double>(cnt);
                            if (avg < best_sad) {
                                best_sad = avg;
                                bdx = dx;
                                bdy = dy;
                            }
                        }
                    }
                }
                out_grid[gy * grid_w + gx] = {bdx, bdy};
            }
        }
    });
}

} // namespace

extern "C" {

OPTICA_EXPORT jlong JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeCreateHdrProSession(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new HdrProSession());
}

OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativePushHdrProFrame(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject bitmap,
    jfloat evOffset
) {
    auto* sess = reinterpret_cast<HdrProSession*>(handle);
    if (!sess || !bitmap) return JNI_FALSE;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width < 16 || info.height < 16) return JNI_FALSE;

    void* ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &ptr) != ANDROID_BITMAP_RESULT_SUCCESS || !ptr) return JNI_FALSE;

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    const int stride = static_cast<int>(info.stride);
    const auto* src = static_cast<const uint8_t*>(ptr);

    HdrProFrame frame;
    frame.width = w;
    frame.height = h;
    frame.ev = evOffset;
    frame.rgba.resize(w * h * 4);
    frame.luma.resize(w * h);

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* srow = src + y * stride;
            uint8_t* drow = frame.rgba.data() + y * w * 4;
            uint8_t* lrow = frame.luma.data() + y * w;
            int x = 0;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
            const uint8x8_t wR = vdup_n_u8(77);
            const uint8x8_t wG = vdup_n_u8(150);
            const uint8x8_t wB = vdup_n_u8(29);
            const uint8x8_t vA = vdup_n_u8(255);
            for (; x + 8 <= w; x += 8) {
                uint8x8x4_t px = vld4_u8(srow + x * 4);
                uint16x8_t acc = vmull_u8(px.val[0], wR);
                acc = vmlal_u8(acc, px.val[1], wG);
                acc = vmlal_u8(acc, px.val[2], wB);
                vst1_u8(lrow + x, vshrn_n_u16(acc, 8));
                px.val[3] = vA;
                vst4_u8(drow + x * 4, px);
            }
#endif
            for (; x < w; ++x) {
                const uint8_t r = srow[x * 4];
                const uint8_t g = srow[x * 4 + 1];
                const uint8_t b = srow[x * 4 + 2];
                drow[x * 4] = r;
                drow[x * 4 + 1] = g;
                drow[x * 4 + 2] = b;
                drow[x * 4 + 3] = 255;
                lrow[x] = static_cast<uint8_t>((77 * r + 150 * g + 29 * b) >> 8);
            }
        }
    });

    AndroidBitmap_unlockPixels(env, bitmap);
    sess->frames.push_back(std::move(frame));
    return JNI_TRUE;
}

static jboolean execute_hdr_pro_merge_impl(
    JNIEnv* env,
    jlong handle,
    jobject outBitmap,
    int mode_tier
) {
    auto* sess = reinterpret_cast<HdrProSession*>(handle);
    if (!sess || sess->frames.empty() || !outBitmap) return JNI_FALSE;

    const int tier = std::clamp(mode_tier, 0, 2); // 0=HDR, 1=HDR+, 2=ENHANCED_HDR
    const int w = sess->frames.front().width;
    const int h = sess->frames.front().height;
    const int n = w * h;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, outBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (static_cast<int>(info.width) != w || static_cast<int>(info.height) != h ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }

    int ref_idx = 0;
    float min_ev = 1e9f;
    for (int i = 0; i < static_cast<int>(sess->frames.size()); ++i) {
        if (sess->frames[i].width == w && sess->frames[i].height == h) {
            const float ae = std::abs(sess->frames[i].ev);
            if (ae < min_ev) {
                min_ev = ae;
                ref_idx = i;
            }
        }
    }

    const float* s2l = optica_srgb_to_linear_lut();
    const uint8_t* l2s = optica_linear_to_srgb_lut();

    const HdrProFrame& ref = sess->frames[ref_idx];
    std::vector<float> acc_r(n), acc_g(n), acc_b(n), acc_w(n);

    optica::parallel_for(0, n, [&](int i0, int i1) {
        for (int i = i0; i < i1; ++i) {
            const float rl = ref.luma[i];
            const float wr = (rl > 222.0f) ? (1.0f - 0.88f * optica::smoothstep(222.0f, 252.0f, rl)) : 1.0f;
            const uint8_t* p = ref.rgba.data() + i * 4;
            acc_r[i] = s2l[p[0]] * wr;
            acc_g[i] = s2l[p[1]] * wr;
            acc_b[i] = s2l[p[2]] * wr;
            acc_w[i] = wr;
        }
    });

    // GCam HDR+ tile-level local alignment + 32px dilated motion-veto map + bilinear sub-pixel merge
    // + joint luma/chroma Tukey biweight hard cutoff (eliminates double-exposure ghosting on moving subjects)
    constexpr int kTileSize = 64;
    constexpr int kMotionTile = 32;
    const int grid_w = std::max(1, (w + kTileSize - 1) / kTileSize);
    const int grid_h = std::max(1, (h + kTileSize - 1) / kTileSize);
    const int mg_w = std::max(1, (w + kMotionTile - 1) / kMotionTile);
    const int mg_h = std::max(1, (h + kMotionTile - 1) / kMotionTile);

    for (int fi = 0; fi < static_cast<int>(sess->frames.size()); ++fi) {
        if (fi == ref_idx) continue;
        const HdrProFrame& alt = sess->frames[fi];
        if (alt.width != w || alt.height != h) continue;

        const float gain = empirical_gain(ref, alt);
        const float srgb_gain = std::pow(gain, 1.0f / 2.2f);
        const std::pair<int, int> shift = estimate_global_shift(ref, alt);
        std::vector<HdrProTileVec> tile_grid;
        align_local_tiles(ref, alt, shift.first, shift.second, srgb_gain, kTileSize, grid_w, grid_h, tile_grid);

        // Pass A: Build 32x32 tile motion-confidence map (1.0 = static, 0.0 = moving subject/limb)
        std::vector<float> raw_static(static_cast<size_t>(mg_w) * mg_h, 1.0f);
        optica::parallel_for(0, mg_h, [&](int my0, int my1) {
            for (int my = my0; my < my1; ++my) {
                const int ys = my * kMotionTile;
                const int ye = std::min(h, ys + kMotionTile);
                const int cy = std::min(h - 1, (ys + ye) / 2);
                const float fgy = (static_cast<float>(cy) + 0.5f) / static_cast<float>(kTileSize) - 0.5f;
                const int gy0 = std::clamp(static_cast<int>(std::floor(fgy)), 0, grid_h - 1);
                const int gy1 = std::min(grid_h - 1, gy0 + 1);
                const float ty = optica::clamp01(fgy - static_cast<float>(gy0));

                for (int mx = 0; mx < mg_w; ++mx) {
                    const int xs = mx * kMotionTile;
                    const int xe = std::min(w, xs + kMotionTile);
                    const int cx = std::min(w - 1, (xs + xe) / 2);
                    const float fgx = (static_cast<float>(cx) + 0.5f) / static_cast<float>(kTileSize) - 0.5f;
                    const int gx0 = std::clamp(static_cast<int>(std::floor(fgx)), 0, grid_w - 1);
                    const int gx1 = std::min(grid_w - 1, gx0 + 1);
                    const float tx = optica::clamp01(fgx - static_cast<float>(gx0));

                    const HdrProTileVec& v00 = tile_grid[gy0 * grid_w + gx0];
                    const HdrProTileVec& v10 = tile_grid[gy0 * grid_w + gx1];
                    const HdrProTileVec& v01 = tile_grid[gy1 * grid_w + gx0];
                    const HdrProTileVec& v11 = tile_grid[gy1 * grid_w + gx1];
                    const int mdx = static_cast<int>(std::lround(
                        (v00.dx * (1.0f - tx) + v10.dx * tx) * (1.0f - ty) +
                        (v01.dx * (1.0f - tx) + v11.dx * tx) * ty
                    ));
                    const int mdy = static_cast<int>(std::lround(
                        (v00.dy * (1.0f - tx) + v10.dy * tx) * (1.0f - ty) +
                        (v01.dy * (1.0f - tx) + v11.dy * tx) * ty
                    ));

                    int total_cnt = 0;
                    int moving_cnt = 0;
                    float err_sum = 0.0f;
                    for (int y = ys; y < ye; y += 2) {
                        const int sy = y + mdy;
                        if (sy < 0 || sy >= h) continue;
                        for (int x = xs; x < xe; x += 2) {
                            const int sx = x + mdx;
                            if (sx < 0 || sx >= w) continue;
                            const int ri = y * w + x;
                            const int ai = sy * w + sx;
                            const float rl = ref.luma[ri];
                            const float al = alt.luma[ai];
                            // Ignore doubly-saturated clipped regions where gain ratio breaks down
                            if (rl > 246.0f && al > 244.0f) continue;

                            const uint8_t* rp = ref.rgba.data() + ri * 4;
                            const uint8_t* ap = alt.rgba.data() + ai * 4;
                            const float l_err = std::abs(al * srgb_gain - rl);
                            const float c_rg = std::abs(
                                static_cast<float>(ap[0] - ap[1]) * srgb_gain -
                                static_cast<float>(rp[0] - rp[1])
                            );
                            const float c_bg = std::abs(
                                static_cast<float>(ap[2] - ap[1]) * srgb_gain -
                                static_cast<float>(rp[2] - rp[1])
                            );
                            const float c_err = 0.5f * (c_rg + c_bg);
                            const float j_err = std::max(l_err, c_err * 1.15f);
                            err_sum += j_err;
                            const float thresh = (alt.ev < -0.15f) ? 20.0f : 16.5f;
                            if (j_err > thresh) {
                                moving_cnt++;
                            }
                            total_cnt++;
                        }
                    }

                    if (total_cnt >= 8) {
                        const float frac = static_cast<float>(moving_cnt) / static_cast<float>(total_cnt);
                        const float mean_err = err_sum / static_cast<float>(total_cnt);
                        const float c_frac = 1.0f - optica::smoothstep(0.06f, 0.20f, frac);
                        const float c_mean = 1.0f - optica::smoothstep(7.5f, 18.0f, mean_err);
                        raw_static[my * mg_w + mx] = std::min(c_frac, c_mean);
                    }
                }
            }
        });

        // Dilate motion veto by 1 tile (min over 3x3 neighborhood) to seal moving limb/hair halos
        std::vector<float> tile_static(static_cast<size_t>(mg_w) * mg_h, 1.0f);
        for (int my = 0; my < mg_h; ++my) {
            const int y0 = std::max(0, my - 1);
            const int y1 = std::min(mg_h - 1, my + 1);
            for (int mx = 0; mx < mg_w; ++mx) {
                const int x0 = std::max(0, mx - 1);
                const int x1 = std::min(mg_w - 1, mx + 1);
                float min_c = raw_static[my * mg_w + mx];
                float neighbor_min = 1.0f;
                for (int ny = y0; ny <= y1; ++ny) {
                    for (int nx = x0; nx <= x1; ++nx) {
                        neighbor_min = std::min(neighbor_min, raw_static[ny * mg_w + nx]);
                    }
                }
                // Feather dilation: any strongly moving neighbor strongly dampens border tiles
                tile_static[my * mg_w + mx] = std::min(min_c, neighbor_min * 0.65f + min_c * 0.35f);
            }
        }

        // Pass B: Sub-pixel bilinear merge with Tukey biweight hard cutoff + tile motion veto
        optica::parallel_for(0, h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                const float fgy = (static_cast<float>(y) + 0.5f) / static_cast<float>(kTileSize) - 0.5f;
                const int gy0 = std::clamp(static_cast<int>(std::floor(fgy)), 0, grid_h - 1);
                const int gy1 = std::min(grid_h - 1, gy0 + 1);
                const float ty = optica::clamp01(fgy - static_cast<float>(gy0));

                const float fmy = (static_cast<float>(y) + 0.5f) / static_cast<float>(kMotionTile) - 0.5f;
                const int my0 = std::clamp(static_cast<int>(std::floor(fmy)), 0, mg_h - 1);
                const int my1 = std::min(mg_h - 1, my0 + 1);
                const float mty = optica::clamp01(fmy - static_cast<float>(my0));
                const int r_row = y * w;

                for (int x = 0; x < w; ++x) {
                    const float fmx = (static_cast<float>(x) + 0.5f) / static_cast<float>(kMotionTile) - 0.5f;
                    const int mx0 = std::clamp(static_cast<int>(std::floor(fmx)), 0, mg_w - 1);
                    const int mx1 = std::min(mg_w - 1, mx0 + 1);
                    const float mtx = optica::clamp01(fmx - static_cast<float>(mx0));
                    const float static_conf =
                        (tile_static[my0 * mg_w + mx0] * (1.0f - mtx) + tile_static[my0 * mg_w + mx1] * mtx) * (1.0f - mty) +
                        (tile_static[my1 * mg_w + mx0] * (1.0f - mtx) + tile_static[my1 * mg_w + mx1] * mtx) * mty;
                    if (static_conf <= 0.04f) continue;

                    const float fgx = (static_cast<float>(x) + 0.5f) / static_cast<float>(kTileSize) - 0.5f;
                    const int gx0 = std::clamp(static_cast<int>(std::floor(fgx)), 0, grid_w - 1);
                    const int gx1 = std::min(grid_w - 1, gx0 + 1);
                    const float tx = optica::clamp01(fgx - static_cast<float>(gx0));

                    const HdrProTileVec& v00 = tile_grid[gy0 * grid_w + gx0];
                    const HdrProTileVec& v10 = tile_grid[gy0 * grid_w + gx1];
                    const HdrProTileVec& v01 = tile_grid[gy1 * grid_w + gx0];
                    const HdrProTileVec& v11 = tile_grid[gy1 * grid_w + gx1];
                    const float fdx = (v00.dx * (1.0f - tx) + v10.dx * tx) * (1.0f - ty) +
                        (v01.dx * (1.0f - tx) + v11.dx * tx) * ty;
                    const float fdy = (v00.dy * (1.0f - tx) + v10.dy * tx) * (1.0f - ty) +
                        (v01.dy * (1.0f - tx) + v11.dy * tx) * ty;

                    // Bilinear sub-pixel sampling prevents multi-frame stacking softness on wood/tile/edges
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

                    const int ri = r_row + x;
                    const uint8_t* rp = ref.rgba.data() + ri * 4;
                    const uint8_t* p00 = alt.rgba.data() + i00 * 4;
                    const uint8_t* p10 = alt.rgba.data() + i10 * 4;
                    const uint8_t* p01 = alt.rgba.data() + i01 * 4;
                    const uint8_t* p11 = alt.rgba.data() + i11 * 4;

                    const float rl = ref.luma[ri];
                    const float al = w00 * alt.luma[i00] + w10 * alt.luma[i10] +
                        w01 * alt.luma[i01] + w11 * alt.luma[i11];
                    const float ar_s = w00 * p00[0] + w10 * p10[0] + w01 * p01[0] + w11 * p11[0];
                    const float ag_s = w00 * p00[1] + w10 * p10[1] + w01 * p01[1] + w11 * p11[1];
                    const float ab_s = w00 * p00[2] + w10 * p10[2] + w01 * p01[2] + w11 * p11[2];

                    const float l_diff = std::abs(al * srgb_gain - rl);
                    const float c_rg = std::abs((ar_s - ag_s) * srgb_gain - static_cast<float>(rp[0] - rp[1]));
                    const float c_bg = std::abs((ab_s - ag_s) * srgb_gain - static_cast<float>(rp[2] - rp[1]));
                    const float c_diff = 0.5f * (c_rg + c_bg);

                    // Joint luma + chroma Tukey biweight with hard zero cutoff (zero transparent ghost silhouettes!)
                    const float l_sigma = std::max(5.5f, 12.0f - 0.030f * rl);
                    const float c_sigma = std::max(6.0f, 13.0f - 0.025f * rl);
                    const float l_norm = l_diff / ((alt.ev < -0.15f) ? std::max(10.5f, l_sigma) : l_sigma);
                    const float c_norm = c_diff / c_sigma;
                    const float r_joint = std::max(l_norm, c_norm) / 2.2f;
                    float gw = 0.0f;
                    if (r_joint < 1.0f) {
                        const float t = 1.0f - r_joint * r_joint;
                        gw = t * t;
                    }

                    // Mertens-style well-exposedness term for clean midtone SNR boost
                    const float alt_norm = al / 255.0f;
                    const float well_exp = std::exp(-((alt_norm - 0.5f) * (alt_norm - 0.5f)) / (2.0f * 0.28f * 0.28f));
                    float wm = 0.0f;

                    if (alt.ev < -0.15f) {
                        const float valid_alt = 1.0f - optica::smoothstep(240.0f, 253.0f, al);
                        // Recover clipped highlights ONLY when tile is static & chroma agrees (never ghost white shirts/dolls!)
                        const float chroma_ok = 1.0f - optica::smoothstep(14.0f, 34.0f, c_diff);
                        const float clip_pull = optica::smoothstep(228.0f, 250.0f, rl) * static_conf * chroma_ok;
                        const float g_eff = std::max(gw, clip_pull);
                        wm = valid_alt * g_eff * static_conf * (0.08f + 2.30f * optica::smoothstep(196.0f, 248.0f, rl));
                    } else if (alt.ev > 0.15f) {
                        const float valid_alt = 1.0f - optica::smoothstep(228.0f, 246.0f, al);
                        const float shadow_zone = 1.0f - optica::smoothstep(28.0f, 148.0f, rl);
                        wm = valid_alt * gw * static_conf * (0.12f + 1.45f * shadow_zone) * (0.65f + 0.35f * well_exp);
                    } else {
                        wm = gw * static_conf * (0.65f + 0.35f * well_exp);
                    }

                    if (wm <= 0.008f) continue;
                    const float ar = w00 * s2l[p00[0]] + w10 * s2l[p10[0]] + w01 * s2l[p01[0]] + w11 * s2l[p11[0]];
                    const float ag = w00 * s2l[p00[1]] + w10 * s2l[p10[1]] + w01 * s2l[p01[1]] + w11 * s2l[p11[1]];
                    const float ab = w00 * s2l[p00[2]] + w10 * s2l[p10[2]] + w01 * s2l[p01[2]] + w11 * s2l[p11[2]];
                    acc_r[ri] += ar * gain * wm;
                    acc_g[ri] += ag * gain * wm;
                    acc_b[ri] += ab * gain * wm;
                    acc_w[ri] += wm;
                }
            }
        });
    }

    // Build linear luminance + normalize merged RGB
    std::vector<float> lin_luma(n);
    optica::parallel_for(0, n, [&](int i0, int i1) {
        for (int i = i0; i < i1; ++i) {
            const float inv = 1.0f / std::max(0.05f, acc_w[i]);
            acc_r[i] = std::clamp(acc_r[i] * inv, 0.0f, 4.0f);
            acc_g[i] = std::clamp(acc_g[i] * inv, 0.0f, 4.0f);
            acc_b[i] = std::clamp(acc_b[i] * inv, 0.0f, 4.0f);
            lin_luma[i] = 0.2126f * acc_r[i] + 0.7152f * acc_g[i] + 0.0722f * acc_b[i];
        }
    });

    // Gentle neutral-midtone WB nudge calms indoor magenta/pink/green cast on white walls/doors
    double wb_r_sum = 0.0, wb_g_sum = 0.0, wb_b_sum = 0.0;
    int wb_cnt = 0;
    const int wb_step = std::max(4, n / 12000);
    for (int i = 0; i < n; i += wb_step) {
        const float lum = lin_luma[i];
        if (lum < 0.15f || lum > 0.85f) continue;
        const float r = acc_r[i];
        const float g = acc_g[i];
        const float b = acc_b[i];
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

    const int ds_w = std::max(8, w / 4);
    const int ds_h = std::max(8, h / 4);
    std::vector<float> ds(ds_w * ds_h), ds_blur(ds_w * ds_h);
    for (int dy = 0; dy < ds_h; ++dy) {
        const int sy = std::min(h - 1, (dy * h) / ds_h);
        for (int dx = 0; dx < ds_w; ++dx) {
            const int sx = std::min(w - 1, (dx * w) / ds_w);
            ds[dy * ds_w + dx] = lin_luma[sy * w + sx];
        }
    }
    optica_guided_filter_unclamped(
        ds.data(),
        ds.data(),
        ds_blur.data(),
        ds_w,
        ds_h,
        std::clamp(std::min(ds_w, ds_h) / 10, 4, 18),
        0.044f
    );

    // Distinct 3-tier Leica/GCam HDR progression
    // 0 = HDR (clean balanced), 1 = HDR+ (richer S-curve & depth), 2 = ENHANCED_HDR (widest latitude & crisp detail)
    const float ev_open_gain = (tier == 2) ? 1.03f : ((tier == 1) ? 1.015f : 1.00f);
    const float sh_gain = (tier == 2) ? 0.32f : ((tier == 1) ? 0.25f : 0.18f);
    const float hi_gain = (tier == 2) ? 0.30f : ((tier == 1) ? 0.24f : 0.18f);
    const float loc_gain = (tier == 2) ? 0.32f : ((tier == 1) ? 0.24f : 0.18f);
    const float s_snap = (tier == 2) ? 0.068f : ((tier == 1) ? 0.050f : 0.032f);
    const float sat_base = (tier == 2) ? 1.11f : ((tier == 1) ? 1.08f : 1.05f);
    const float sharp_gain = (tier == 2) ? 0.36f : ((tier == 1) ? 0.22f : 0.08f);

    void* out_ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &out_ptr) != ANDROID_BITMAP_RESULT_SUCCESS || !out_ptr) {
        return JNI_FALSE;
    }
    const int out_stride = static_cast<int>(info.stride);
    auto* out_base = static_cast<uint8_t*>(out_ptr);
    const float sx_s = static_cast<float>(ds_w - 1) / std::max(1, w - 1);
    const float sy_s = static_cast<float>(ds_h - 1) / std::max(1, h - 1);

    // Track mapped luma only when dual-scale sharpening pass is active (HDR+ / Enhanced)
    std::vector<uint8_t> sharp_luma;
    const bool do_sharpen = (sharp_gain > 0.05f && w >= 12 && h >= 12);
    if (do_sharpen) {
        sharp_luma.resize(n);
    }

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float fy_f = y * sy_s;
            const int iy0 = std::clamp(static_cast<int>(fy_f), 0, ds_h - 1);
            const int iy1 = std::min(ds_h - 1, iy0 + 1);
            const float fy = fy_f - iy0;
            uint8_t* out_row = out_base + y * out_stride;

            for (int x = 0; x < w; ++x) {
                const float fx_f = x * sx_s;
                const int ix0 = std::clamp(static_cast<int>(fx_f), 0, ds_w - 1);
                const int ix1 = std::min(ds_w - 1, ix0 + 1);
                const float fx = fx_f - ix0;
                const float loc = (ds_blur[iy0 * ds_w + ix0] * (1.0f - fx) + ds_blur[iy0 * ds_w + ix1] * fx) * (1.0f - fy) +
                    (ds_blur[iy1 * ds_w + ix0] * (1.0f - fx) + ds_blur[iy1 * ds_w + ix1] * fx) * fy;

                const int i = y * w + x;
                const float r_wb = acc_r[i] * wb_r;
                const float g_wb = acc_g[i] * wb_g;
                const float b_wb = acc_b[i] * wb_b;
                const float lum = std::max(1e-5f, 0.2126f * r_wb + 0.7152f * g_wb + 0.0722f * b_wb);

                // Clean black-point anchor + subtle midtone S-curve snap scaled by tier
                const float black_toe = 1.0f - 0.10f * (1.0f - optica::smoothstep(0.0f, 0.07f, lum));
                const float s_mid = 1.0f + s_snap * (optica::smoothstep(0.22f, 0.62f, lum) - (1.0f - optica::smoothstep(0.03f, 0.20f, lum)));
                const float sh_z = (1.0f - optica::smoothstep(0.04f, 0.26f, loc)) * optica::smoothstep(0.012f, 0.055f, lum);
                const float hi_z = optica::smoothstep(0.52f, 1.40f, loc);
                const float px_hi = 1.0f - 0.06f * optica::smoothstep(0.68f, 1.36f, lum);

                // Edge-aware local micro-contrast gives real 3D pop on wood, tiles, and fabric
                const float detail = std::clamp((lum + 0.07f) / (loc + 0.07f), 0.86f, 1.18f);
                const float snr_gate = optica::smoothstep(0.022f, 0.09f, lum) * (1.0f - 0.45f * optica::smoothstep(0.76f, 1.0f, lum));
                const float local_contrast = 1.0f + (detail - 1.0f) * (loc_gain * snr_gate);

                const float adapted = std::max(1e-5f, lum * ev_open_gain * black_toe * s_mid * (1.0f + sh_z * sh_gain) * (1.0f - hi_z * hi_gain) * px_hi * local_contrast);
                const float mapped = hdr_filmic(adapted);

                const float ls = mapped / lum;
                float rr = r_wb * ls;
                float gg = g_wb * ls;
                float bb = b_wb * ls;

                const float hi_desat = 1.0f - 0.08f * optica::smoothstep(0.80f, 1.0f, mapped);
                const float sh_desat = 0.94f + 0.06f * optica::smoothstep(0.02f, 0.14f, mapped);
                const float sat = sat_base * hi_desat * sh_desat;

                rr = optica::clamp01(mapped + (rr - mapped) * sat);
                gg = optica::clamp01(mapped + (gg - mapped) * sat);
                bb = optica::clamp01(mapped + (bb - mapped) * sat);

                const uint8_t sr = l2s[std::clamp(static_cast<int>(rr * 4095.0f + 0.5f), 0, 4095)];
                const uint8_t sg = l2s[std::clamp(static_cast<int>(gg * 4095.0f + 0.5f), 0, 4095)];
                const uint8_t sb = l2s[std::clamp(static_cast<int>(bb * 4095.0f + 0.5f), 0, 4095)];
                uint8_t* p = out_row + x * 4;
                p[0] = sr;
                p[1] = sg;
                p[2] = sb;
                p[3] = 255;
                if (do_sharpen) {
                    sharp_luma[i] = static_cast<uint8_t>((77 * sr + 150 * sg + 29 * sb) >> 8);
                }
            }
        }
    });

    // Noise-cored overshoot-clamped dual-scale luma sharpening pass (makes Enhanced visibly crisper than HDR)
    if (do_sharpen) {
        std::vector<int8_t> deltas(n, 0);
        optica::parallel_for(2, h - 2, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                const uint8_t* l0 = sharp_luma.data() + (y - 2) * w;
                const uint8_t* l1 = sharp_luma.data() + (y - 1) * w;
                const uint8_t* l2 = sharp_luma.data() + y * w;
                const uint8_t* l3 = sharp_luma.data() + (y + 1) * w;
                const uint8_t* l4 = sharp_luma.data() + (y + 2) * w;
                int8_t* drow = deltas.data() + y * w;
                for (int x = 2; x < w - 2; ++x) {
                    const float lc = static_cast<float>(l2[x]);
                    const float l_l = static_cast<float>(l2[x - 1]);
                    const float l_r = static_cast<float>(l2[x + 1]);
                    const float l_u = static_cast<float>(l1[x]);
                    const float l_d = static_cast<float>(l3[x]);
                    const float avg1 = 0.25f * (l_l + l_r + l_u + l_d);
                    const float avg2 = 0.25f * (
                        static_cast<float>(l2[x - 2]) + static_cast<float>(l2[x + 2]) +
                        static_cast<float>(l0[x]) + static_cast<float>(l4[x])
                    );
                    const float hf1 = lc - avg1;
                    const float hf2 = lc - avg2;
                    const float edge = std::max(std::abs(hf1), std::abs(hf2));
                    const float coring = (lc < 42.0f) ? 6.0f : ((lc < 100.0f) ? 3.8f : 2.6f);
                    if (edge <= coring) continue;

                    const float mask = std::clamp((edge - coring) / 14.0f, 0.0f, 1.0f);
                    const float hi_guard = 1.0f - 0.45f * optica::smoothstep(192.0f, 246.0f, lc);
                    const float local_min = std::min(lc, std::min(std::min(l_l, l_r), std::min(l_u, l_d))) - 2.0f;
                    const float local_max = std::max(lc, std::max(std::max(l_l, l_r), std::max(l_u, l_d))) + 2.0f;
                    float target = lc + (hf1 * 0.72f + hf2 * 0.34f) * sharp_gain * mask * hi_guard;
                    target = std::clamp(target, local_min, local_max);
                    const int d = std::clamp(static_cast<int>(std::lround(target - lc)), -12, 12);
                    drow[x] = static_cast<int8_t>(d);
                }
            }
        });

        optica::parallel_for(2, h - 2, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                uint8_t* out_row = out_base + y * out_stride;
                const int8_t* drow = deltas.data() + y * w;
                for (int x = 2; x < w - 2; ++x) {
                    const int d = drow[x];
                    if (d == 0) continue;
                    uint8_t* p = out_row + x * 4;
                    p[0] = static_cast<uint8_t>(std::clamp(static_cast<int>(p[0]) + d, 0, 255));
                    p[1] = static_cast<uint8_t>(std::clamp(static_cast<int>(p[1]) + d, 0, 255));
                    p[2] = static_cast<uint8_t>(std::clamp(static_cast<int>(p[2]) + d, 0, 255));
                }
            }
        });
    }

    AndroidBitmap_unlockPixels(env, outBitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeExecuteHdrProMergeWithMode(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject outBitmap,
    jint modeTier
) {
    return execute_hdr_pro_merge_impl(env, handle, outBitmap, static_cast<int>(modeTier));
}

OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeExecuteHdrProMerge(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject outBitmap
) {
    return execute_hdr_pro_merge_impl(env, handle, outBitmap, 1);
}

OPTICA_EXPORT void JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeReleaseHdrProSession(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<HdrProSession*>(handle);
}

} // extern "C"
