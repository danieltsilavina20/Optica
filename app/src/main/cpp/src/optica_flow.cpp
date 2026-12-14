#include "optica_core.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <vector>

namespace {

struct SmallRgb {
    int w = 0;
    int h = 0;
    std::vector<float> r, g, b, l;
};

bool downsample_bitmap(JNIEnv* env, jobject bitmap, int tw, int th, SmallRgb& out) {
    if (!bitmap) return false;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return false;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return false;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return false;
    }

    const int sw = static_cast<int>(info.width);
    const int sh = static_cast<int>(info.height);
    const uint8_t* src = static_cast<const uint8_t*>(pixels);

    out.w = tw;
    out.h = th;
    out.r.resize(tw * th);
    out.g.resize(tw * th);
    out.b.resize(tw * th);
    out.l.resize(tw * th);

    for (int y = 0; y < th; ++y) {
        const int sy = std::clamp((y * sh) / th, 0, sh - 1);
        const uint8_t* row = src + sy * info.stride;
        for (int x = 0; x < tw; ++x) {
            const int sx = std::clamp((x * sw) / tw, 0, sw - 1);
            const int p = sx * 4;
            const float fr = row[p];
            const float fg = row[p + 1];
            const float fb = row[p + 2];
            const int idx = y * tw + x;
            out.r[idx] = fr;
            out.g[idx] = fg;
            out.b[idx] = fb;
            out.l[idx] = (77.0f * fr + 150.0f * fg + 29.0f * fb) / 256.0f;
        }
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    return true;
}

} // namespace

extern "C" {

/**
 * Computes fast inter-lens translation & photometric RGB bridge parameters:
 * outParams[0] = dxNorm (horizontal parallax compensation in [-0.15..0.15])
 * outParams[1] = dyNorm (vertical parallax compensation in [-0.15..0.15])
 * outParams[2] = gainR  (color/exposure match ratio)
 * outParams[3] = gainG
 * outParams[4] = gainB
 * outParams[5] = confidence (0..1)
 */
OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeEstimateZoomHandoverParams(
    JNIEnv* env,
    jobject,
    jobject prev_bitmap,
    jobject next_bitmap,
    jfloatArray out_params
) {
    if (!prev_bitmap || !next_bitmap || !out_params) return JNI_FALSE;
    if (env->GetArrayLength(out_params) < 6) return JNI_FALSE;

    SmallRgb prev_s, next_s;
    constexpr int kW = 128;
    constexpr int kH = 96;
    if (!downsample_bitmap(env, prev_bitmap, kW, kH, prev_s)) return JNI_FALSE;
    if (!downsample_bitmap(env, next_bitmap, kW, kH, next_s)) return JNI_FALSE;

    double pr = 0, pg = 0, pb = 0, nr = 0, ng = 0, nb = 0;
    const int n = kW * kH;
    for (int i = 0; i < n; ++i) {
        pr += prev_s.r[i]; pg += prev_s.g[i]; pb += prev_s.b[i];
        nr += next_s.r[i]; ng += next_s.g[i]; nb += next_s.b[i];
    }
    const float gain_r = std::clamp(static_cast<float>(nr / std::max(1.0, pr)), 0.72f, 1.38f);
    const float gain_g = std::clamp(static_cast<float>(ng / std::max(1.0, pg)), 0.72f, 1.38f);
    const float gain_b = std::clamp(static_cast<float>(nb / std::max(1.0, pb)), 0.72f, 1.38f);

    const float pl_mean = static_cast<float>((77 * pr + 150 * pg + 29 * pb) / (256.0 * n));
    const float nl_mean = static_cast<float>((77 * nr + 150 * ng + 29 * nb) / (256.0 * n));
    const float l_gain = std::clamp(nl_mean / std::max(4.0f, pl_mean), 0.70f, 1.40f);

    constexpr int kShift = 12;
    int best_dx = 0, best_dy = 0;
    double best_sad = 1e18;
    for (int dy = -kShift; dy <= kShift; dy += 2) {
        for (int dx = -kShift; dx <= kShift; dx += 2) {
            double sad = 0.0;
            int cnt = 0;
            for (int y = kShift; y < kH - kShift; y += 2) {
                for (int x = kShift; x < kW - kShift; x += 2) {
                    const float p = prev_s.l[y * kW + x] * l_gain;
                    const float q = next_s.l[(y + dy) * kW + (x + dx)];
                    sad += std::abs(p - q);
                    ++cnt;
                }
            }
            const double avg = sad / std::max(1, cnt);
            if (avg < best_sad) {
                best_sad = avg;
                best_dx = dx;
                best_dy = dy;
            }
        }
    }

    const float conf = std::clamp(1.0f - static_cast<float>(best_sad) / 48.0f, 0.0f, 1.0f);
    jfloat res[6] = {
        std::clamp(static_cast<float>(best_dx) / static_cast<float>(kW), -0.12f, 0.12f),
        std::clamp(static_cast<float>(best_dy) / static_cast<float>(kH), -0.12f, 0.12f),
        gain_r,
        gain_g,
        gain_b,
        conf
    };
    env->SetFloatArrayRegion(out_params, 0, 6, res);
    return JNI_TRUE;
}

} // extern "C"
