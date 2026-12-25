#include "optica_core.h"

#include <algorithm>
#include <android/bitmap.h>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <utility>
#include <vector>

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
    // Open luminous middle-grey anchored filmic curve: 0.18 -> ~0.201 (+0.16 EV), zero black crush, silky highlight headroom
    const float num = x * (2.40f * x + 0.36f);
    const float den = x * (2.40f * x + 0.40f) + 0.56f;
    return optica::clamp01(num / den);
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
            for (int x = 0; x < w; ++x) {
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

OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeExecuteHdrProMerge(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject outBitmap
) {
    auto* sess = reinterpret_cast<HdrProSession*>(handle);
    if (!sess || sess->frames.empty() || !outBitmap) return JNI_FALSE;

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

    // Tile-aware linear merge with robust motion ghost rejection
    for (int fi = 0; fi < static_cast<int>(sess->frames.size()); ++fi) {
        if (fi == ref_idx) continue;
        const HdrProFrame& alt = sess->frames[fi];
        if (alt.width != w || alt.height != h) continue;

        const float gain = empirical_gain(ref, alt);
        const float srgb_gain = std::pow(gain, 1.0f / 2.2f);
        const std::pair<int, int> shift = estimate_global_shift(ref, alt);
        const int dx = shift.first;
        const int dy = shift.second;

        optica::parallel_for(0, h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                const int sy = y + dy;
                if (sy < 0 || sy >= h) continue;
                const int r_row = y * w;
                const int a_row = sy * w;
                for (int x = 0; x < w; ++x) {
                    const int sx = x + dx;
                    if (sx < 0 || sx >= w) continue;
                    const int ri = r_row + x;
                    const int ai = a_row + sx;

                    const float rl = ref.luma[ri];
                    const float al = alt.luma[ai];
                    const float diff = std::abs(al * srgb_gain - rl);
                    // Continuous Gaussian ghost weight prevents patchy hard seams around edges & motion
                    const float ghost_sigma = (alt.ev < -0.15f) ? 20.0f : 16.0f;
                    const float gw = std::exp(-(diff * diff) / (2.0f * ghost_sigma * ghost_sigma));
                    float wm = 0.0f;

                    if (alt.ev < -0.15f) {
                        const float valid_alt = 1.0f - optica::smoothstep(240.0f, 253.0f, al);
                        const float clip_pull = optica::smoothstep(220.0f, 248.0f, rl);
                        const float g_eff = std::max(gw, clip_pull);
                        wm = valid_alt * g_eff * (0.20f + 1.85f * optica::smoothstep(148.0f, 242.0f, rl));
                    } else if (alt.ev > 0.15f) {
                        const float valid_alt = 1.0f - optica::smoothstep(232.0f, 250.0f, al);
                        const float shadow_zone = 1.0f - optica::smoothstep(32.0f, 168.0f, rl);
                        wm = valid_alt * gw * (0.25f + 1.35f * shadow_zone);
                    } else {
                        wm = gw;
                    }

                    if (wm <= 0.005f) continue;
                    const uint8_t* ap = alt.rgba.data() + ai * 4;
                    acc_r[ri] += s2l[ap[0]] * gain * wm;
                    acc_g[ri] += s2l[ap[1]] * gain * wm;
                    acc_b[ri] += s2l[ap[2]] * gain * wm;
                    acc_w[ri] += wm;
                }
            }
        });
    }

    // Build linear luminance + downsampled guided local tone base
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
        0.048f
    );

    void* out_ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &out_ptr) != ANDROID_BITMAP_RESULT_SUCCESS || !out_ptr) {
        return JNI_FALSE;
    }
    const int out_stride = static_cast<int>(info.stride);
    auto* out_base = static_cast<uint8_t*>(out_ptr);
    const float sx_s = static_cast<float>(ds_w - 1) / std::max(1, w - 1);
    const float sy_s = static_cast<float>(ds_h - 1) / std::max(1, h - 1);
    const float inv_hw = 1.0f / std::max(1.0f, w * 0.5f);
    const float inv_hh = 1.0f / std::max(1.0f, h * 0.5f);

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float fy_f = y * sy_s;
            const int iy0 = std::clamp(static_cast<int>(fy_f), 0, ds_h - 1);
            const int iy1 = std::min(ds_h - 1, iy0 + 1);
            const float fy = fy_f - iy0;
            const float ny = (static_cast<float>(y) - h * 0.5f) * inv_hh;
            const float ny2 = ny * ny;
            uint8_t* out_row = out_base + y * out_stride;

            for (int x = 0; x < w; ++x) {
                const float fx_f = x * sx_s;
                const int ix0 = std::clamp(static_cast<int>(fx_f), 0, ds_w - 1);
                const int ix1 = std::min(ds_w - 1, ix0 + 1);
                const float fx = fx_f - ix0;
                const float loc = (ds_blur[iy0 * ds_w + ix0] * (1.0f - fx) + ds_blur[iy0 * ds_w + ix1] * fx) * (1.0f - fy) +
                    (ds_blur[iy1 * ds_w + ix0] * (1.0f - fx) + ds_blur[iy1 * ds_w + ix1] * fx) * fy;

                const int i = y * w + x;
                const float lum = lin_luma[i];

                // Clean natural GCam/Leica HDR response: silky tone roll-off with zero blotchy halos
                const float ev_open_gain = 1.04f;
                const float black_toe = 1.0f - 0.025f * (1.0f - optica::smoothstep(0.0f, 0.025f, lum));
                const float sh_z = (1.0f - optica::smoothstep(0.04f, 0.28f, loc)) * optica::smoothstep(0.008f, 0.04f, lum);
                const float hi_z = optica::smoothstep(0.54f, 1.42f, loc);
                const float px_hi = 1.0f - 0.06f * optica::smoothstep(0.70f, 1.38f, lum);

                // Restrained edge-aware micro-contrast avoids watercolor halos & splatter
                const float detail = std::clamp((lum + 0.08f) / (loc + 0.08f), 0.90f, 1.12f);
                const float snr_gate = optica::smoothstep(0.025f, 0.095f, lum) * (1.0f - 0.55f * optica::smoothstep(0.72f, 1.0f, lum));
                const float local_contrast = 1.0f + (detail - 1.0f) * (0.06f * snr_gate);

                const float adapted = std::max(1e-5f, lum * ev_open_gain * black_toe * (1.0f + sh_z * 0.24f) * (1.0f - hi_z * 0.22f) * px_hi * local_contrast);
                const float mapped = hdr_filmic(adapted);

                // Very subtle corner framing (<= 2.5%) keeps image airy and luminous
                const float nx = (static_cast<float>(x) - w * 0.5f) * inv_hw;
                const float vig_t = optica::clamp01(((nx * nx + ny2) - 0.72f) / 1.28f);
                const float vig_lum = mapped * (1.0f - 0.025f * vig_t);

                const float ls = vig_lum / std::max(1e-5f, lum);
                float rr = acc_r[i] * ls;
                float gg = acc_g[i] * ls;
                float bb = acc_b[i] * ls;

                const float max_c = std::max(rr, std::max(gg, bb));
                const float min_c = std::min(rr, std::min(gg, bb));
                const float chroma_norm = (max_c > 1e-4f) ? (max_c - min_c) / max_c : 0.0f;
                const float anchor_lum = vig_lum * (1.0f - 0.018f * chroma_norm * optica::clamp01(1.0f - vig_lum));

                const float hi_desat = 1.0f - 0.24f * optica::smoothstep(0.66f, 1.0f, vig_lum);
                const float sh_desat = 0.88f + 0.12f * optica::smoothstep(0.015f, 0.14f, vig_lum);
                const float sat = 1.00f * hi_desat * sh_desat;

                const float warm_mask = optica::smoothstep(0.14f, 0.36f, vig_lum) * (1.0f - optica::smoothstep(0.62f, 0.88f, vig_lum));
                rr *= (1.0f + 0.008f * warm_mask);
                bb *= (1.0f - 0.008f * warm_mask);

                rr = optica::clamp01(anchor_lum + (rr - anchor_lum) * sat);
                gg = optica::clamp01(anchor_lum + (gg - anchor_lum) * sat);
                bb = optica::clamp01(anchor_lum + (bb - anchor_lum) * sat);

                uint8_t* p = out_row + x * 4;
                p[0] = l2s[std::clamp(static_cast<int>(rr * 4095.0f + 0.5f), 0, 4095)];
                p[1] = l2s[std::clamp(static_cast<int>(gg * 4095.0f + 0.5f), 0, 4095)];
                p[2] = l2s[std::clamp(static_cast<int>(bb * 4095.0f + 0.5f), 0, 4095)];
                p[3] = 255;
            }
        }
    });

    AndroidBitmap_unlockPixels(env, outBitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT void JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeReleaseHdrProSession(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<HdrProSession*>(handle);
}

} // extern "C"
