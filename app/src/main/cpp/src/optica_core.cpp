#include "optica_core.h"

#include <algorithm>
#include <cmath>
#include <jni.h>
#include <thread>
#include <vector>

namespace {

struct LutTables {
    float srgb_to_lin[256];
    uint8_t lin_to_srgb[4097];

    LutTables() {
        for (int i = 0; i < 256; ++i) {
            const double norm = static_cast<double>(i) / 255.0;
            srgb_to_lin[i] = static_cast<float>(std::pow(norm, 2.2));
        }
        for (int i = 0; i <= 4096; ++i) {
            const double norm = std::clamp(static_cast<double>(i) / 4096.0, 0.0, 1.0);
            const int v = static_cast<int>(std::lround(std::pow(norm, 1.0 / 2.2) * 255.0));
            lin_to_srgb[i] = static_cast<uint8_t>(std::clamp(v, 0, 255));
        }
    }
};

const LutTables& get_luts() {
    static const LutTables tables;
    return tables;
}

} // namespace

namespace optica {

void parallel_for(int start, int end, const std::function<void(int, int)>& worker) {
    const int total = end - start;
    if (total <= 0) return;

    const int hw = static_cast<int>(std::thread::hardware_concurrency());
    const int max_threads = std::clamp(hw > 0 ? hw : 4, 2, 6);
    if (total < 48 || max_threads <= 1) {
        worker(start, end);
        return;
    }

    const int num_threads = std::min(max_threads, total);
    std::vector<std::thread> pool;
    pool.reserve(num_threads - 1);

    const int chunk = (total + num_threads - 1) / num_threads;
    for (int t = 1; t < num_threads; ++t) {
        const int s = start + t * chunk;
        const int e = std::min(end, s + chunk);
        if (s < e) {
            pool.emplace_back([&, s, e]() { worker(s, e); });
        }
    }
    worker(start, std::min(end, start + chunk));
    for (auto& th : pool) {
        th.join();
    }
}

} // namespace optica

extern "C" {

const float* optica_srgb_to_linear_lut() {
    return get_luts().srgb_to_lin;
}

const uint8_t* optica_linear_to_srgb_lut() {
    return get_luts().lin_to_srgb;
}

void optica_box_mean(
    const float* src,
    float* tmp,
    float* dst,
    int width,
    int height,
    int radius
) {
    if (width <= 0 || height <= 0) return;
    const int r = std::max(1, radius);

    optica::parallel_for(0, height, [&](int y0, int y1) {
        std::vector<float> prefix(width + 1, 0.0f);
        for (int y = y0; y < y1; ++y) {
            const float* row = src + y * width;
            float* out_row = tmp + y * width;
            prefix[0] = 0.0f;
            for (int x = 0; x < width; ++x) {
                prefix[x + 1] = prefix[x] + row[x];
            }
            for (int x = 0; x < width; ++x) {
                const int lx = std::max(0, x - r);
                const int rx = std::min(width - 1, x + r);
                out_row[x] = (prefix[rx + 1] - prefix[lx]) / static_cast<float>(rx - lx + 1);
            }
        }
    });

    optica::parallel_for(0, width, [&](int x0, int x1) {
        std::vector<float> prefix(height + 1, 0.0f);
        for (int x = x0; x < x1; ++x) {
            prefix[0] = 0.0f;
            for (int y = 0; y < height; ++y) {
                prefix[y + 1] = prefix[y] + tmp[y * width + x];
            }
            for (int y = 0; y < height; ++y) {
                const int uy = std::max(0, y - r);
                const int dy = std::min(height - 1, y + r);
                dst[y * width + x] = (prefix[dy + 1] - prefix[uy]) / static_cast<float>(dy - uy + 1);
            }
        }
    });
}

static void guided_filter_impl(
    const float* guide,
    const float* src,
    float* out,
    int width,
    int height,
    int radius,
    float eps,
    bool clamp_unit
) {
    const int n = width * height;
    if (n <= 0) return;

    std::vector<float> ii(n), ip(n);
    for (int i = 0; i < n; ++i) {
        const float g = guide[i];
        ii[i] = g * g;
        ip[i] = g * src[i];
    }

    std::vector<float> tmp(n);
    std::vector<float> meanI(n), meanP(n), meanII(n), meanIP(n);

    optica_box_mean(guide, tmp.data(), meanI.data(), width, height, radius);
    optica_box_mean(src, tmp.data(), meanP.data(), width, height, radius);
    optica_box_mean(ii.data(), tmp.data(), meanII.data(), width, height, radius);
    optica_box_mean(ip.data(), tmp.data(), meanIP.data(), width, height, radius);

    std::vector<float> a(n), b(n);
    for (int i = 0; i < n; ++i) {
        const float mI = meanI[i];
        const float mP = meanP[i];
        const float varI = std::max(0.0f, meanII[i] - mI * mI);
        const float covIP = meanIP[i] - mI * mP;
        const float ak = covIP / (varI + eps);
        a[i] = ak;
        b[i] = mP - ak * mI;
    }

    std::vector<float> meanA(n), meanB(n);
    optica_box_mean(a.data(), tmp.data(), meanA.data(), width, height, radius);
    optica_box_mean(b.data(), tmp.data(), meanB.data(), width, height, radius);

    if (clamp_unit) {
        for (int i = 0; i < n; ++i) {
            out[i] = optica::clamp01(meanA[i] * guide[i] + meanB[i]);
        }
    } else {
        for (int i = 0; i < n; ++i) {
            out[i] = std::max(0.0f, meanA[i] * guide[i] + meanB[i]);
        }
    }
}

void optica_guided_filter(
    const float* guide,
    const float* src,
    float* out,
    int width,
    int height,
    int radius,
    float eps
) {
    guided_filter_impl(guide, src, out, width, height, radius, eps, true);
}

void optica_guided_filter_unclamped(
    const float* guide,
    const float* src,
    float* out,
    int width,
    int height,
    int radius,
    float eps
) {
    guided_filter_impl(guide, src, out, width, height, radius, eps, false);
}

void optica_separable_gaussian_3ch(
    const float* in_r,
    const float* in_g,
    const float* in_b,
    float* out_r,
    float* out_g,
    float* out_b,
    int width,
    int height,
    int radius,
    float sigma
) {
    const int r = std::max(1, radius);
    const float s = std::max(0.6f, sigma);
    std::vector<float> kernel(r * 2 + 1);
    float ksum = 0.0f;
    for (int k = -r; k <= r; ++k) {
        const float w = std::exp(-static_cast<float>(k * k) / (2.0f * s * s));
        kernel[k + r] = w;
        ksum += w;
    }
    for (float& w : kernel) w /= ksum;

    const int n = width * height;
    std::vector<float> tmp_r(n), tmp_g(n), tmp_b(n);

    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int off = y * width;
            for (int x = 0; x < width; ++x) {
                float ar = 0.0f, ag = 0.0f, ab = 0.0f;
                for (int k = -r; k <= r; ++k) {
                    const int sx = std::clamp(x + k, 0, width - 1);
                    const float w = kernel[k + r];
                    ar += in_r[off + sx] * w;
                    ag += in_g[off + sx] * w;
                    ab += in_b[off + sx] * w;
                }
                tmp_r[off + x] = ar;
                tmp_g[off + x] = ag;
                tmp_b[off + x] = ab;
            }
        }
    });

    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int off = y * width;
            for (int x = 0; x < width; ++x) {
                float ar = 0.0f, ag = 0.0f, ab = 0.0f;
                for (int k = -r; k <= r; ++k) {
                    const int sy = std::clamp(y + k, 0, height - 1);
                    const int idx = sy * width + x;
                    const float w = kernel[k + r];
                    ar += tmp_r[idx] * w;
                    ag += tmp_g[idx] * w;
                    ab += tmp_b[idx] * w;
                }
                out_r[off + x] = ar;
                out_g[off + x] = ag;
                out_b[off + x] = ab;
            }
        }
    });
}

OPTICA_EXPORT JNIEXPORT jint JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeGetCoreVersion(JNIEnv*, jobject) {
    return 102;
}

} // extern "C"
