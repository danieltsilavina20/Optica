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

namespace {

constexpr float kTwoPi = 6.28318530718f;
constexpr float kGoldenAngle = 2.39996322973f;
constexpr int kBlades = 9;

// 9-blade rounded polygon aperture transmittance (smooth radial antialiasing, zero polygonal harshness).
inline float aperture_blade_radius(float theta, float roundness) {
    const float sector = kTwoPi / static_cast<float>(kBlades);
    const float a = std::fmod(std::fabs(theta), sector) - sector * 0.5f;
    const float poly = std::cos(sector * 0.5f) / std::max(0.25f, std::cos(a));
    return poly * (1.0f - roundness) + roundness;
}

} // namespace

extern "C" {

OPTICA_EXPORT jint JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeGetPsfVersion(JNIEnv*, jobject) {
    return 100;
}

/**
 * Physically based 9-blade rounded aperture-disc CoC bokeh renderer in linear light.
 * - Background is pre-isolated from sharp foreground (zero halo bleed around ears/hair/shoulders).
 * - Uses adaptive working resolution when maxBlurRadiusPx is large for fast Snapdragon 730G execution.
 * - Subtle optical cat's-eye squeeze toward frame corners + linear-light specular highlight bloom.
 */
OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeRenderAperturePsfBokeh(
    JNIEnv* env,
    jobject,
    jobject bitmap,
    jbyteArray alphaBytes,
    jbyteArray cocBytes,
    jint maskW,
    jint maskH,
    jfloat maxBlurRadiusPx,
    jfloat apertureFStop,
    jfloat highlightBoost
) {
    if (!bitmap || !alphaBytes || !cocBytes || maskW < 8 || maskH < 8) {
        return JNI_FALSE;
    }

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width < 32 || info.height < 32) {
        return JNI_FALSE;
    }

    const int mw = static_cast<int>(maskW);
    const int mh = static_cast<int>(maskH);
    const int mcount = mw * mh;
    if (env->GetArrayLength(alphaBytes) < mcount || env->GetArrayLength(cocBytes) < mcount) {
        return JNI_FALSE;
    }

    void* pixels_ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels_ptr) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels_ptr) {
        return JNI_FALSE;
    }

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    const int stride = static_cast<int>(info.stride);
    auto* base = static_cast<uint8_t*>(pixels_ptr);

    std::vector<uint8_t> alpha_u8(mcount);
    std::vector<uint8_t> coc_u8(mcount);
    env->GetByteArrayRegion(alphaBytes, 0, mcount, reinterpret_cast<jbyte*>(alpha_u8.data()));
    env->GetByteArrayRegion(cocBytes, 0, mcount, reinterpret_cast<jbyte*>(coc_u8.data()));

    const float* s2l = optica_srgb_to_linear_lut();
    const uint8_t* l2s = optica_linear_to_srgb_lut();

    const float clamped_r = std::clamp(maxBlurRadiusPx, 2.0f, 52.0f);
    const float fstop = std::clamp(apertureFStop, 1.4f, 8.0f);
    // Wider apertures stay rounder; stopped-down apertures show slightly firmer 9-blade geometry.
    const float roundness = std::clamp(0.86f - (fstop - 1.4f) * 0.045f, 0.56f, 0.88f);
    const float spec_gain = std::clamp(highlightBoost, 0.0f, 1.4f);

    // Choose crisp working scale so large DSLR blurs run smoothly and stay silky without stippling.
    const int ds = (clamped_r > 24.0f) ? 3 : ((clamped_r > 10.0f) ? 2 : 1);
    const int dw = std::max(16, (w + ds - 1) / ds);
    const int dh = std::max(16, (h + ds - 1) / ds);
    const int dn = dw * dh;
    const float work_radius = std::max(2.0f, clamped_r / static_cast<float>(ds));

    std::vector<float> lin_r(dn, 0.0f);
    std::vector<float> lin_g(dn, 0.0f);
    std::vector<float> lin_b(dn, 0.0f);
    std::vector<float> bg_w(dn, 0.0f);
    std::vector<float> work_coc(dn, 0.0f);

    const float sx_m = static_cast<float>(mw - 1) / static_cast<float>(std::max(1, dw - 1));
    const float sy_m = static_cast<float>(mh - 1) / static_cast<float>(std::max(1, dh - 1));

    // Step 1: Build premultiplied background-only linear buffer (eliminates foreground halo bleeding).
    optica::parallel_for(0, dh, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int iy0 = y * ds;
            const int iy1 = std::min(h, iy0 + ds);
            const int my = std::clamp(static_cast<int>(y * sy_m + 0.5f), 0, mh - 1);
            for (int x = 0; x < dw; ++x) {
                const int ix0 = x * ds;
                const int ix1 = std::min(w, ix0 + ds);
                const int mx = std::clamp(static_cast<int>(x * sx_m + 0.5f), 0, mw - 1);
                const int midx = my * mw + mx;

                const float a = static_cast<float>(alpha_u8[midx]) / 255.0f;
                const float c = static_cast<float>(coc_u8[midx]) / 255.0f;
                const float bw = 1.0f - optica::smoothstep(0.10f, 0.78f, a);

                float sr = 0.0f, sg = 0.0f, sb = 0.0f;
                int cnt = 0;
                for (int py = iy0; py < iy1; ++py) {
                    const uint8_t* prow = base + py * stride;
                    for (int px = ix0; px < ix1; ++px) {
                        const uint8_t* p = prow + px * 4;
                        sr += s2l[p[0]];
                        sg += s2l[p[1]];
                        sb += s2l[p[2]];
                        cnt++;
                    }
                }
                const float inv_c = 1.0f / static_cast<float>(std::max(1, cnt));
                const int idx = y * dw + x;
                lin_r[idx] = sr * inv_c * bw;
                lin_g[idx] = sg * inv_c * bw;
                lin_b[idx] = sb * inv_c * bw;
                bg_w[idx] = bw;
                work_coc[idx] = c * bw;
            }
        }
    });

    // Step 2: Precompute smooth Vogel-disk 9-blade kernel taps (dense enough for zero stippling).
    const int tap_count = (work_radius > 12.0f) ? 64 : 44;
    struct Tap {
        float dx;
        float dy;
        float r_norm;
        float base_w;
    };
    std::vector<Tap> taps(tap_count);
    for (int i = 0; i < tap_count; ++i) {
        const float fi = static_cast<float>(i);
        const float r_base = std::sqrt((fi + 0.5f) / static_cast<float>(tap_count));
        const float theta = fi * kGoldenAngle;
        const float blade_scale = aperture_blade_radius(theta, roundness);
        const float r = r_base * blade_scale;
        // Subtle optical rim ring lift for authentic DSLR specular discs (smooth, never harsh doughnut).
        const float rim = 0.88f + 0.24f * optica::smoothstep(0.62f, 0.96f, r_base);
        taps[i] = { std::cos(theta) * r, std::sin(theta) * r, r_base, rim };
    }

    // Step 3: Render PSF gather in linear light on working buffer.
    std::vector<float> out_r(dn, 0.0f);
    std::vector<float> out_g(dn, 0.0f);
    std::vector<float> out_b(dn, 0.0f);
    std::vector<float> out_w(dn, 0.0f);

    const float inv_hw = 1.0f / std::max(1.0f, dw * 0.5f);
    const float inv_hh = 1.0f / std::max(1.0f, dh * 0.5f);

    optica::parallel_for(0, dh, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float ny = (static_cast<float>(y) - dh * 0.5f) * inv_hh;
            for (int x = 0; x < dw; ++x) {
                const int idx = y * dw + x;
                const float coc = work_coc[idx];
                if (coc <= 0.015f) {
                    out_r[idx] = lin_r[idx];
                    out_g[idx] = lin_g[idx];
                    out_b[idx] = lin_b[idx];
                    out_w[idx] = bg_w[idx];
                    continue;
                }

                const float nx = (static_cast<float>(x) - dw * 0.5f) * inv_hw;
                const float rad2 = nx * nx + ny * ny;
                // Gentle peripheral optical cat's-eye squeeze (max ~22% in extreme corners).
                const float squeeze = 1.0f - std::clamp(rad2 * 0.14f, 0.0f, 0.22f);
                const float len = std::max(1e-4f, std::sqrt(rad2));
                const float rx_dir = nx / len;
                const float ry_dir = ny / len;

                const float local_r = std::max(1.0f, coc * work_radius);
                float sr = 0.0f, sg = 0.0f, sb = 0.0f, sw = 0.0f;

                for (int t = 0; t < tap_count; ++t) {
                    const Tap& tp = taps[t];
                    float tx = tp.dx;
                    float ty = tp.dy;
                    if (squeeze < 0.995f) {
                        // Compress along radial axis for classic Summilux/Noctilux swirl bokeh.
                        const float proj = tx * rx_dir + ty * ry_dir;
                        const float delta = proj * (squeeze - 1.0f);
                        tx += rx_dir * delta;
                        ty += ry_dir * delta;
                    }
                    const int sx = std::clamp(static_cast<int>(std::lround(static_cast<float>(x) + tx * local_r)), 0, dw - 1);
                    const int sy = std::clamp(static_cast<int>(std::lround(static_cast<float>(y) + ty * local_r)), 0, dh - 1);
                    const int sidx = sy * dw + sx;

                    const float bw = bg_w[sidx];
                    if (bw < 0.04f) continue;

                    const float r_val = lin_r[sidx];
                    const float g_val = lin_g[sidx];
                    const float b_val = lin_b[sidx];
                    const float inv_bw = 1.0f / std::max(0.05f, bw);
                    const float ur = r_val * inv_bw;
                    const float ug = g_val * inv_bw;
                    const float ub = b_val * inv_bw;
                    const float lum = 0.2126f * ur + 0.7152f * ug + 0.0722f * ub;

                    // Specular highlight energy boost in linear light for silky luminous bokeh balls.
                    const float hi = std::max(0.0f, lum - 0.42f);
                    const float spec = 1.0f + hi * spec_gain * (0.45f + 0.55f * optica::smoothstep(0.30f, 0.90f, coc));
                    const float wt = tp.base_w * bw;
                    sr += ur * wt * spec;
                    sg += ug * wt * spec;
                    sb += ub * wt * spec;
                    sw += wt;
                }

                if (sw > 1e-4f) {
                    float mr = sr / sw;
                    float mg = sg / sw;
                    float mb = sb / sw;
                    // Smooth highlight shoulder roll-off to avoid clipped white pancake discs.
                    const float lum_o = 0.2126f * mr + 0.7152f * mg + 0.0722f * mb;
                    const float mapped = lum_o / (1.0f + std::max(0.0f, lum_o - 0.86f) * 0.28f);
                    if (lum_o > 1e-4f) {
                        const float k = mapped / lum_o;
                        mr *= k;
                        mg *= k;
                        mb *= k;
                    }
                    out_r[idx] = mr;
                    out_g[idx] = mg;
                    out_b[idx] = mb;
                    out_w[idx] = optica::clamp01(sw / static_cast<float>(tap_count * 0.35f));
                } else {
                    out_r[idx] = lin_r[idx];
                    out_g[idx] = lin_g[idx];
                    out_b[idx] = lin_b[idx];
                    out_w[idx] = bg_w[idx];
                }
            }
        }
    });

    // Step 4: Composite silky linear-light PSF bokeh back under razor-sharp foreground.
    const float fx_d = static_cast<float>(dw - 1) / static_cast<float>(std::max(1, w - 1));
    const float fy_d = static_cast<float>(dh - 1) / static_cast<float>(std::max(1, h - 1));
    const float fx_m = static_cast<float>(mw - 1) / static_cast<float>(std::max(1, w - 1));
    const float fy_m = static_cast<float>(mh - 1) / static_cast<float>(std::max(1, h - 1));

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* row = base + y * stride;
            const float fyd = static_cast<float>(y) * fy_d;
            const int dy0 = std::clamp(static_cast<int>(fyd), 0, dh - 1);
            const int dy1 = std::min(dh - 1, dy0 + 1);
            const float wy = fyd - static_cast<float>(dy0);
            const int my = std::clamp(static_cast<int>(y * fy_m + 0.5f), 0, mh - 1);
            const int mrow = my * mw;

            for (int x = 0; x < w; ++x) {
                const int mx = std::clamp(static_cast<int>(x * fx_m + 0.5f), 0, mw - 1);
                const int midx = mrow + mx;
                const float a = static_cast<float>(alpha_u8[midx]) / 255.0f;
                const float coc = static_cast<float>(coc_u8[midx]) / 255.0f;

                // Protect sharp subject & focal plane strictly (zero edge smear).
                if (a >= 0.94f || coc <= 0.02f) continue;

                const float fxd = static_cast<float>(x) * fx_d;
                const int dx0 = std::clamp(static_cast<int>(fxd), 0, dw - 1);
                const int dx1 = std::min(dw - 1, dx0 + 1);
                const float wx = fxd - static_cast<float>(dx0);

                const int i00 = dy0 * dw + dx0;
                const int i10 = dy0 * dw + dx1;
                const int i01 = dy1 * dw + dx0;
                const int i11 = dy1 * dw + dx1;

                const float w00 = (1.0f - wx) * (1.0f - wy);
                const float w10 = wx * (1.0f - wy);
                const float w01 = (1.0f - wx) * wy;
                const float w11 = wx * wy;

                const float br = out_r[i00] * w00 + out_r[i10] * w10 + out_r[i01] * w01 + out_r[i11] * w11;
                const float bg = out_g[i00] * w00 + out_g[i10] * w10 + out_g[i01] * w01 + out_g[i11] * w11;
                const float bb = out_b[i00] * w00 + out_b[i10] * w10 + out_b[i01] * w01 + out_b[i11] * w11;
                const float bw = out_w[i00] * w00 + out_w[i10] * w10 + out_w[i01] * w01 + out_w[i11] * w11;
                if (bw <= 0.05f) continue;

                uint8_t* p = row + x * 4;
                const float sr = s2l[p[0]];
                const float sg = s2l[p[1]];
                const float sb = s2l[p[2]];

                const float bg_mix = (1.0f - optica::smoothstep(0.18f, 0.90f, a)) *
                    optica::smoothstep(0.02f, 0.24f, coc) *
                    optica::smoothstep(0.05f, 0.40f, bw);

                const float or_l = optica::clamp01(sr * (1.0f - bg_mix) + br * bg_mix);
                const float og_l = optica::clamp01(sg * (1.0f - bg_mix) + bg * bg_mix);
                const float ob_l = optica::clamp01(sb * (1.0f - bg_mix) + bb * bg_mix);

                p[0] = l2s[std::clamp(static_cast<int>(std::lround(or_l * 4095.0f)), 0, 4095)];
                p[1] = l2s[std::clamp(static_cast<int>(std::lround(og_l * 4095.0f)), 0, 4095)];
                p[2] = l2s[std::clamp(static_cast<int>(std::lround(ob_l * 4095.0f)), 0, 4095)];
            }
        }
    });

    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

} // extern "C"
