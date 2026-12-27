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

inline float color_dist2_norm(float r1, float g1, float b1, float r2, float g2, float b2) {
    const float dr = r1 - r2;
    const float dg = g1 - g2;
    const float db = b1 - b2;
    // Emphasize chrominance differences slightly so bright sky vs dark hair separates cleanly.
    const float dl = 0.2126f * dr + 0.7152f * dg + 0.0722f * db;
    return (dr * dr + dg * dg + db * db) * 0.65f + dl * dl * 0.55f;
}

inline void sample_bilinear_rgba(
    const uint8_t* base,
    int img_w,
    int img_h,
    int stride,
    float fx,
    float fy,
    float& out_r,
    float& out_g,
    float& out_b
) {
    const float cx = std::clamp(fx, 0.0f, static_cast<float>(img_w - 1));
    const float cy = std::clamp(fy, 0.0f, static_cast<float>(img_h - 1));
    const int x0 = static_cast<int>(cx);
    const int y0 = static_cast<int>(cy);
    const int x1 = std::min(x0 + 1, img_w - 1);
    const int y1 = std::min(y0 + 1, img_h - 1);
    const float tx = cx - static_cast<float>(x0);
    const float ty = cy - static_cast<float>(y0);
    const float w00 = (1.0f - tx) * (1.0f - ty);
    const float w10 = tx * (1.0f - ty);
    const float w01 = (1.0f - tx) * ty;
    const float w11 = tx * ty;

    const uint8_t* p00 = base + y0 * stride + x0 * 4;
    const uint8_t* p10 = base + y0 * stride + x1 * 4;
    const uint8_t* p01 = base + y1 * stride + x0 * 4;
    const uint8_t* p11 = base + y1 * stride + x1 * 4;

    out_r = (p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11) / 255.0f;
    out_g = (p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11) / 255.0f;
    out_b = (p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11) / 255.0f;
}

inline float sample_bilinear_f(const std::vector<float>& buf, int w, int h, float fx, float fy) {
    const float cx = std::clamp(fx, 0.0f, static_cast<float>(w - 1));
    const float cy = std::clamp(fy, 0.0f, static_cast<float>(h - 1));
    const int x0 = static_cast<int>(cx);
    const int y0 = static_cast<int>(cy);
    const int x1 = std::min(x0 + 1, w - 1);
    const int y1 = std::min(y0 + 1, h - 1);
    const float tx = cx - static_cast<float>(x0);
    const float ty = cy - static_cast<float>(y0);
    const float v00 = buf[y0 * w + x0];
    const float v10 = buf[y0 * w + x1];
    const float v01 = buf[y1 * w + x0];
    const float v11 = buf[y1 * w + x1];
    return (v00 * (1.0f - tx) + v10 * tx) * (1.0f - ty) +
           (v01 * (1.0f - tx) + v11 * tx) * ty;
}

} // namespace

extern "C" {

OPTICA_EXPORT jint JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeGetMatteVersion(JNIEnv*, jobject) {
    return 100;
}

/**
 * Chrominance-guided wispy hair/ear/glasses matte refinement + foreground color decontamination.
 * - Polishes semi-transparent boundary alpha [0.05..0.94] against RGB edges from srcBitmap.
 * - Estimates pure nearby interior foreground color and removes sky/wall color spill on rim pixels.
 * - Writes refined alpha back into alphaBytes AND decontaminates boundary pixels in srcBitmap.
 */
OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeRefineHairAndDecontaminateBitmap(
    JNIEnv* env,
    jobject,
    jobject srcBitmap,
    jbyteArray alphaBytes,
    jint maskW,
    jint maskH,
    jfloat decontaminateStrength
) {
    if (!srcBitmap || !alphaBytes || maskW < 8 || maskH < 8) {
        return JNI_FALSE;
    }

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, srcBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width < 16 || info.height < 16) {
        return JNI_FALSE;
    }

    const int mw = static_cast<int>(maskW);
    const int mh = static_cast<int>(maskH);
    const int mcount = mw * mh;
    if (env->GetArrayLength(alphaBytes) < mcount) {
        return JNI_FALSE;
    }

    void* pixels_ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBitmap, &pixels_ptr) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels_ptr) {
        return JNI_FALSE;
    }

    const int img_w = static_cast<int>(info.width);
    const int img_h = static_cast<int>(info.height);
    const int stride = static_cast<int>(info.stride);
    auto* base = static_cast<uint8_t*>(pixels_ptr);

    std::vector<uint8_t> raw_alpha_u8(mcount);
    env->GetByteArrayRegion(alphaBytes, 0, mcount, reinterpret_cast<jbyte*>(raw_alpha_u8.data()));

    // Downsampled RGB guide aligned with mask grid (mw x mh)
    std::vector<float> guide_r(mcount);
    std::vector<float> guide_g(mcount);
    std::vector<float> guide_b(mcount);
    std::vector<float> alpha_src(mcount);

    const float sx = static_cast<float>(img_w - 1) / static_cast<float>(std::max(1, mw - 1));
    const float sy = static_cast<float>(img_h - 1) / static_cast<float>(std::max(1, mh - 1));

    optica::parallel_for(0, mh, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int row = y * mw;
            const float fy = static_cast<float>(y) * sy;
            for (int x = 0; x < mw; ++x) {
                const int idx = row + x;
                alpha_src[idx] = static_cast<float>(raw_alpha_u8[idx]) / 255.0f;
                sample_bilinear_rgba(
                    base, img_w, img_h, stride,
                    static_cast<float>(x) * sx, fy,
                    guide_r[idx], guide_g[idx], guide_b[idx]
                );
            }
        }
    });

    // Build chrominance-weighted guide luma + guided-filter polish on matte
    std::vector<float> guide_l(mcount);
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
    {
        int i = 0;
        const float32x4_t cR = vdupq_n_f32(0.2126f);
        const float32x4_t cG = vdupq_n_f32(0.7152f);
        const float32x4_t cB = vdupq_n_f32(0.0722f);
        for (; i + 4 <= mcount; i += 4) {
            float32x4_t vr = vld1q_f32(guide_r.data() + i);
            float32x4_t vg = vld1q_f32(guide_g.data() + i);
            float32x4_t vb = vld1q_f32(guide_b.data() + i);
            float32x4_t vl = vmlaq_f32(vmlaq_f32(vmulq_f32(vr, cR), vg, cG), vb, cB);
            vst1q_f32(guide_l.data() + i, vl);
        }
        for (; i < mcount; ++i) {
            guide_l[i] = 0.2126f * guide_r[i] + 0.7152f * guide_g[i] + 0.0722f * guide_b[i];
        }
    }
#else
    for (int i = 0; i < mcount; ++i) {
        guide_l[i] = 0.2126f * guide_r[i] + 0.7152f * guide_g[i] + 0.0722f * guide_b[i];
    }
#endif

    std::vector<float> alpha_gf(mcount);
    optica_guided_filter(guide_l.data(), alpha_src.data(), alpha_gf.data(), mw, mh, 2, 1.1e-3f);

    // Chrominance-aware bilateral refinement strictly on transition band + build interior fg/bg color fields
    std::vector<float> alpha_out(mcount);
    std::vector<float> fg_r(mcount, 0.0f), fg_g(mcount, 0.0f), fg_b(mcount, 0.0f), fg_w(mcount, 0.0f);
    std::vector<float> bg_r(mcount, 0.0f), bg_g(mcount, 0.0f), bg_b(mcount, 0.0f), bg_w(mcount, 0.0f);

    optica::parallel_for(0, mh, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int row = y * mw;
            for (int x = 0; x < mw; ++x) {
                const int idx = row + x;
                const float a0 = alpha_src[idx];
                const float ag = alpha_gf[idx];

                // Solid interior/exterior stays locked
                if (a0 >= 0.96f && ag >= 0.90f) {
                    alpha_out[idx] = std::max(a0, ag);
                    fg_r[idx] = guide_r[idx];
                    fg_g[idx] = guide_g[idx];
                    fg_b[idx] = guide_b[idx];
                    fg_w[idx] = 1.0f;
                    continue;
                }
                if (a0 <= 0.03f && ag <= 0.06f) {
                    alpha_out[idx] = std::min(a0, ag);
                    bg_r[idx] = guide_r[idx];
                    bg_g[idx] = guide_g[idx];
                    bg_b[idx] = guide_b[idx];
                    bg_w[idx] = 1.0f;
                    continue;
                }

                const float rc = guide_r[idx];
                const float gc = guide_g[idx];
                const float bc = guide_b[idx];
                float sum_a = ag * 1.6f;
                float sum_w = 1.6f;
                float fsum_r = 0.0f, fsum_g = 0.0f, fsum_b = 0.0f, fsum_w = 0.0f;
                float bsum_r = 0.0f, bsum_g = 0.0f, bsum_b = 0.0f, bsum_w = 0.0f;

                for (int dy = -1; dy <= 1; ++dy) {
                    const int ny = std::clamp(y + dy, 0, mh - 1);
                    for (int dx = -1; dx <= 1; ++dx) {
                        if (dx == 0 && dy == 0) continue;
                        const int nx = std::clamp(x + dx, 0, mw - 1);
                        const int nidx = ny * mw + nx;
                        const float na = alpha_gf[nidx];
                        const float d2 = color_dist2_norm(rc, gc, bc, guide_r[nidx], guide_g[nidx], guide_b[nidx]);
                        const float spatial = 1.0f / (1.0f + static_cast<float>(dx * dx + dy * dy) * 0.45f);
                        const float cw = std::exp(-d2 * 42.0f) * spatial;
                        sum_a += na * cw;
                        sum_w += cw;

                        if (alpha_src[nidx] >= 0.88f) {
                            fsum_r += guide_r[nidx] * spatial;
                            fsum_g += guide_g[nidx] * spatial;
                            fsum_b += guide_b[nidx] * spatial;
                            fsum_w += spatial;
                        } else if (alpha_src[nidx] <= 0.14f) {
                            bsum_r += guide_r[nidx] * spatial;
                            bsum_g += guide_g[nidx] * spatial;
                            bsum_b += guide_b[nidx] * spatial;
                            bsum_w += spatial;
                        }
                    }
                }

                const float refined = optica::clamp01(sum_a / std::max(1e-4f, sum_w));
                // Preserve solid faces/ears while sharpening fine hair wisps
                alpha_out[idx] = (a0 > 0.86f) ? std::max(refined, a0 * 0.94f) : refined;
                if (fsum_w > 1e-4f) {
                    fg_r[idx] = fsum_r / fsum_w;
                    fg_g[idx] = fsum_g / fsum_w;
                    fg_b[idx] = fsum_b / fsum_w;
                    fg_w[idx] = 1.0f;
                }
                if (bsum_w > 1e-4f) {
                    bg_r[idx] = bsum_r / bsum_w;
                    bg_g[idx] = bsum_g / bsum_w;
                    bg_b[idx] = bsum_b / bsum_w;
                    bg_w[idx] = 1.0f;
                }
            }
        }
    });

    // Write refined alpha back into alphaBytes
    std::vector<uint8_t> out_alpha_u8(mcount);
    for (int i = 0; i < mcount; ++i) {
        out_alpha_u8[i] = optica::clamp_u8(static_cast<int>(std::lround(alpha_out[i] * 255.0f)));
    }
    env->SetByteArrayRegion(alphaBytes, 0, mcount, reinterpret_cast<const jbyte*>(out_alpha_u8.data()));

    // Apply subtle foreground color decontamination onto semi-transparent edge pixels of srcBitmap
    const float d_str = std::clamp(decontaminateStrength, 0.0f, 0.85f);
    if (d_str > 0.02f) {
        const float inv_sx = static_cast<float>(mw - 1) / static_cast<float>(std::max(1, img_w - 1));
        const float inv_sy = static_cast<float>(mh - 1) / static_cast<float>(std::max(1, img_h - 1));

        optica::parallel_for(0, img_h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                uint8_t* row = base + y * stride;
                const float fmy = static_cast<float>(y) * inv_sy;
                for (int x = 0; x < img_w; ++x) {
                    const float fmx = static_cast<float>(x) * inv_sx;
                    const float a = sample_bilinear_f(alpha_out, mw, mh, fmx, fmy);
                    // Restrict decontamination strictly to mixed foreground edge [0.35..0.82]:
                    // NEVER paint dark hair color outward onto bright sky pixels outside the subject!
                    if (a < 0.35f || a > 0.82f) {
                        continue;
                    }
                    const float fw = sample_bilinear_f(fg_w, mw, mh, fmx, fmy);
                    const float bw = sample_bilinear_f(bg_w, mw, mh, fmx, fmy);
                    if (fw < 0.45f || bw < 0.45f) {
                        continue;
                    }
                    const float fr = sample_bilinear_f(fg_r, mw, mh, fmx, fmy);
                    const float fg = sample_bilinear_f(fg_g, mw, mh, fmx, fmy);
                    const float fb = sample_bilinear_f(fg_b, mw, mh, fmx, fmy);
                    const float br = sample_bilinear_f(bg_r, mw, mh, fmx, fmy);
                    const float bg = sample_bilinear_f(bg_g, mw, mh, fmx, fmy);
                    const float bb = sample_bilinear_f(bg_b, mw, mh, fmx, fmy);

                    uint8_t* p = row + x * 4;
                    const float cr = static_cast<float>(p[0]) / 255.0f;
                    const float cg = static_cast<float>(p[1]) / 255.0f;
                    const float cb = static_cast<float>(p[2]) / 255.0f;

                    const float bg_l = 0.2126f * br + 0.7152f * bg + 0.0722f * bb;
                    const float fg_l = 0.2126f * fr + 0.7152f * fg + 0.0722f * fb;
                    const float cur_l = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb;

                    const float spill = (bg_l > fg_l + 0.12f)
                        ? optica::clamp01((cur_l - fg_l) / std::max(0.08f, bg_l - fg_l))
                        : 0.0f;
                    const float rim = 1.0f - optica::smoothstep(0.55f, 0.82f, a);
                    const float mix_t = std::clamp(d_str * rim * (0.30f + 0.70f * spill), 0.0f, 0.65f);

                    const float nr = cr * (1.0f - mix_t) + fr * mix_t;
                    const float ng = cg * (1.0f - mix_t) + fg * mix_t;
                    const float nb = cb * (1.0f - mix_t) + fb * mix_t;

                    p[0] = optica::clamp_u8(static_cast<int>(std::lround(nr * 255.0f)));
                    p[1] = optica::clamp_u8(static_cast<int>(std::lround(ng * 255.0f)));
                    p[2] = optica::clamp_u8(static_cast<int>(std::lround(nb * 255.0f)));
                }
            }
        });
    }

    AndroidBitmap_unlockPixels(env, srcBitmap);
    return JNI_TRUE;
}

} // extern "C"
