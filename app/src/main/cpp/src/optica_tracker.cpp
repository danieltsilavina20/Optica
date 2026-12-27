#include "optica_core.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

namespace {

inline float compute_sad_shift(
    const uint8_t* prev_luma,
    const uint8_t* cur_luma,
    int w,
    int h,
    int dx,
    int dy,
    int pad_x,
    int pad_y,
    int& out_count
) {
    const int x0 = pad_x;
    const int x1 = w - pad_x;
    const int y0 = pad_y;
    const int y1 = h - pad_y;
    uint32_t sum = 0;
    int cnt = 0;

    for (int y = y0; y < y1; y += 2) {
        const uint8_t* prow = prev_luma + y * w;
        const uint8_t* crow = cur_luma + (y + dy) * w;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
        int x = x0;
        uint32x4_t vacc = vdupq_n_u32(0);
        for (; x + 8 <= x1; x += 8) {
            const uint8x8_t pv = vld1_u8(prow + x);
            const uint8x8_t cv = vld1_u8(crow + x + dx);
            const uint8x8_t diff = vabd_u8(pv, cv);
            const uint16x4_t psum = vpaddl_u8(diff);
            vacc = vaddw_u16(vacc, psum);
            cnt += 8;
        }
        uint32_t tmp[4];
        vst1q_u32(tmp, vacc);
        sum += tmp[0] + tmp[1] + tmp[2] + tmp[3];
        for (; x < x1; ++x) {
            const int d = static_cast<int>(prow[x]) - static_cast<int>(crow[x + dx]);
            sum += static_cast<uint32_t>(d < 0 ? -d : d);
            cnt++;
        }
#else
        for (int x = x0; x < x1; x += 2) {
            const int d = static_cast<int>(prow[x]) - static_cast<int>(crow[x + dx]);
            sum += static_cast<uint32_t>(d < 0 ? -d : d);
            cnt++;
        }
#endif
    }
    out_count = cnt;
    return (cnt > 0) ? static_cast<float>(sum) / static_cast<float>(cnt) : 255.0f;
}

} // namespace

extern "C" {

OPTICA_EXPORT jint JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeGetTrackerVersion(JNIEnv*, jobject) {
    return 100;
}

/**
 * Fast NEON rigid translation estimator between consecutive downsampled luma frames.
 * Writes normalized shift (dxNorm, dyNorm, confidence) into outDxDyConf[0..2] in < 1 ms.
 */
OPTICA_EXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeEstimateRigidMaskShift(
    JNIEnv* env,
    jobject,
    jbyteArray prevLuma,
    jbyteArray curLuma,
    jint width,
    jint height,
    jint maxShiftPx,
    jfloatArray outDxDyConf
) {
    if (!prevLuma || !curLuma || !outDxDyConf || width < 16 || height < 16) {
        return JNI_FALSE;
    }
    if (env->GetArrayLength(outDxDyConf) < 3) {
        return JNI_FALSE;
    }
    const int n = static_cast<int>(width) * static_cast<int>(height);
    if (env->GetArrayLength(prevLuma) < n || env->GetArrayLength(curLuma) < n) {
        return JNI_FALSE;
    }

    std::vector<uint8_t> prev(n);
    std::vector<uint8_t> cur(n);
    env->GetByteArrayRegion(prevLuma, 0, n, reinterpret_cast<jbyte*>(prev.data()));
    env->GetByteArrayRegion(curLuma, 0, n, reinterpret_cast<jbyte*>(cur.data()));

    const int w = static_cast<int>(width);
    const int h = static_cast<int>(height);
    const int max_s = std::clamp(static_cast<int>(maxShiftPx), 2, std::min(w, h) / 6);

    // Reject completely flat/blank frames using variance proxy.
    double l_sum = 0.0;
    double l_sq = 0.0;
    int var_cnt = 0;
    for (int i = 0; i < n; i += 4) {
        const double v = static_cast<double>(cur[i]);
        l_sum += v;
        l_sq += v * v;
        var_cnt++;
    }
    const double mean = l_sum / std::max(1, var_cnt);
    const double var = std::max(0.0, l_sq / std::max(1, var_cnt) - mean * mean);
    if (var < 36.0) {
        const jfloat zero[3] = { 0.0f, 0.0f, 0.0f };
        env->SetFloatArrayRegion(outDxDyConf, 0, 3, zero);
        return JNI_TRUE;
    }

    const int pad_x = max_s + 2;
    const int pad_y = max_s + 2;
    int cnt = 0;

    // Coarse step-2 search
    int best_dx = 0;
    int best_dy = 0;
    float best_sad = 1e9f;
    float zero_sad = compute_sad_shift(prev.data(), cur.data(), w, h, 0, 0, pad_x, pad_y, cnt);

    for (int dy = -max_s; dy <= max_s; dy += 2) {
        for (int dx = -max_s; dx <= max_s; dx += 2) {
            const float s = compute_sad_shift(prev.data(), cur.data(), w, h, dx, dy, pad_x, pad_y, cnt);
            if (s < best_sad) {
                best_sad = s;
                best_dx = dx;
                best_dy = dy;
            }
        }
    }

    // Fine step-1 neighborhood refinement
    const int f_cx = best_dx;
    const int f_cy = best_dy;
    for (int dy = std::max(-max_s, f_cy - 2); dy <= std::min(max_s, f_cy + 2); ++dy) {
        for (int dx = std::max(-max_s, f_cx - 2); dx <= std::min(max_s, f_cx + 2); ++dx) {
            const float s = compute_sad_shift(prev.data(), cur.data(), w, h, dx, dy, pad_x, pad_y, cnt);
            if (s < best_sad) {
                best_sad = s;
                best_dx = dx;
                best_dy = dy;
            }
        }
    }

    // Sub-pixel parabolic interpolation
    float sub_dx = static_cast<float>(best_dx);
    float sub_dy = static_cast<float>(best_dy);
    if (best_dx > -max_s && best_dx < max_s) {
        const float sl = compute_sad_shift(prev.data(), cur.data(), w, h, best_dx - 1, best_dy, pad_x, pad_y, cnt);
        const float sr = compute_sad_shift(prev.data(), cur.data(), w, h, best_dx + 1, best_dy, pad_x, pad_y, cnt);
        const float denom = sl - 2.0f * best_sad + sr;
        if (denom > 1e-4f) {
            sub_dx += std::clamp(0.5f * (sl - sr) / denom, -0.5f, 0.5f);
        }
    }
    if (best_dy > -max_s && best_dy < max_s) {
        const float su = compute_sad_shift(prev.data(), cur.data(), w, h, best_dx, best_dy - 1, pad_x, pad_y, cnt);
        const float sd = compute_sad_shift(prev.data(), cur.data(), w, h, best_dx, best_dy + 1, pad_x, pad_y, cnt);
        const float denom = su - 2.0f * best_sad + sd;
        if (denom > 1e-4f) {
            sub_dy += std::clamp(0.5f * (su - sd) / denom, -0.5f, 0.5f);
        }
    }

    const float improve = std::max(0.0f, zero_sad - best_sad);
    const float quality = optica::clamp01(1.0f - best_sad / 48.0f);
    const float margin = optica::clamp01(improve / 4.5f);
    // High confidence when frame matches well (including static zero shift with crisp SAD).
    const float conf = (best_dx == 0 && best_dy == 0)
        ? optica::clamp01(0.45f + 0.55f * quality)
        : optica::clamp01(quality * 0.60f + margin * 0.40f);

    const jfloat out[3] = {
        sub_dx / static_cast<float>(w),
        sub_dy / static_cast<float>(h),
        conf
    };
    env->SetFloatArrayRegion(outDxDyConf, 0, 3, out);
    return JNI_TRUE;
}

} // extern "C"
