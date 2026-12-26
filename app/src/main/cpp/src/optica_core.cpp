#include "optica_core.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <jni.h>
#include <mutex>
#include <thread>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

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

thread_local bool g_is_pool_worker = false;

/**
 * Persistent work-stealing thread pool for ARM64 big.LITTLE SoCs (e.g. Snapdragon 730G).
 * Eliminates OS thread spawn/join overhead across 50+ parallel_for call sites.
 * Intentionally leaked on process exit to avoid Bionic dlclose/atexit thread-join deadlocks.
 */
class OpticaThreadPool {
public:
    explicit OpticaThreadPool(int total_threads)
        : total_threads_(std::clamp(total_threads, 2, 6)) {
        const int bg_workers = total_threads_ - 1;
        workers_.reserve(bg_workers);
        for (int i = 0; i < bg_workers; ++i) {
            workers_.emplace_back([this]() { worker_loop(); });
        }
    }

    int total_threads() const { return total_threads_; }

    void dispatch(int start, int end, const std::function<void(int, int)>& worker) {
        const int total = end - start;
        if (total <= 0) return;

        // Nested call or busy pool: execute inline on caller thread (zero deadlock risk)
        if (g_is_pool_worker || !dispatch_mutex_.try_lock()) {
            worker(start, end);
            return;
        }

        const int num_chunks = std::min(total, total_threads_ * 2);
        const int chunk_size = (total + num_chunks - 1) / num_chunks;
        const int active_bg = std::min(static_cast<int>(workers_.size()), num_chunks - 1);

        {
            std::lock_guard<std::mutex> lock(task_mutex_);
            task_fn_ = &worker;
            task_start_ = start;
            task_end_ = end;
            task_chunk_size_ = chunk_size;
            task_num_chunks_ = num_chunks;
            next_chunk_.store(0, std::memory_order_relaxed);
            remaining_workers_ = active_bg;
            active_bg_limit_ = active_bg;
            ++generation_;
        }

        if (active_bg > 0) {
            cv_work_.notify_all();
        }

        // Calling thread participates in stealing chunks alongside workers
        run_chunks();

        if (active_bg > 0) {
            std::unique_lock<std::mutex> lock(task_mutex_);
            cv_done_.wait(lock, [this]() { return remaining_workers_ == 0; });
        }

        task_fn_ = nullptr;
        dispatch_mutex_.unlock();
    }

private:
    void run_chunks() {
        const auto* fn = task_fn_;
        if (!fn) return;
        const int start = task_start_;
        const int end = task_end_;
        const int chunk_size = task_chunk_size_;
        const int num_chunks = task_num_chunks_;

        while (true) {
            const int idx = next_chunk_.fetch_add(1, std::memory_order_relaxed);
            if (idx >= num_chunks) break;
            const int s = start + idx * chunk_size;
            const int e = std::min(end, s + chunk_size);
            if (s < e) {
                (*fn)(s, e);
            }
        }
    }

    void worker_loop() {
        g_is_pool_worker = true;
        uint64_t seen_gen = 0;
        while (true) {
            {
                std::unique_lock<std::mutex> lock(task_mutex_);
                cv_work_.wait(lock, [this, &seen_gen]() {
                    return stop_ || generation_ != seen_gen;
                });
                if (stop_) return;
                seen_gen = generation_;
            }

            if (active_bg_limit_ > 0) {
                run_chunks();
                std::lock_guard<std::mutex> lock(task_mutex_);
                if (remaining_workers_ > 0) {
                    --remaining_workers_;
                    if (remaining_workers_ == 0) {
                        cv_done_.notify_one();
                    }
                }
            }
        }
    }

    int total_threads_;
    std::vector<std::thread> workers_;
    std::mutex dispatch_mutex_;
    std::mutex task_mutex_;
    std::condition_variable cv_work_;
    std::condition_variable cv_done_;
    uint64_t generation_ = 0;
    int remaining_workers_ = 0;
    int active_bg_limit_ = 0;
    bool stop_ = false;

    const std::function<void(int, int)>* task_fn_ = nullptr;
    int task_start_ = 0;
    int task_end_ = 0;
    int task_chunk_size_ = 1;
    int task_num_chunks_ = 0;
    std::atomic<int> next_chunk_{0};
};

OpticaThreadPool& get_thread_pool() {
    static OpticaThreadPool* pool = []() {
        const int hw = static_cast<int>(std::thread::hardware_concurrency());
        return new OpticaThreadPool(hw > 0 ? hw : 4);
    }();
    return *pool;
}

inline void yuv_full_range_to_rgba(int y_val, int u_val, int v_val, uint8_t* dst) {
    const int u = u_val - 128;
    const int v = v_val - 128;
    const int r = y_val + ((359 * v) >> 8);
    const int g = y_val - ((88 * u + 183 * v) >> 8);
    const int b = y_val + ((454 * u) >> 8);
    dst[0] = optica::clamp_u8(r);
    dst[1] = optica::clamp_u8(g);
    dst[2] = optica::clamp_u8(b);
    dst[3] = 255;
}

} // namespace

namespace optica {

void parallel_for(int start, int end, const std::function<void(int, int)>& worker) {
    const int total = end - start;
    if (total <= 0) return;
    if (total < 48) {
        worker(start, end);
        return;
    }
    get_thread_pool().dispatch(start, end, worker);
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
            float acc = 0.0f;
            prefix[0] = 0.0f;
            for (int x = 0; x < width; ++x) {
                acc += row[x];
                prefix[x + 1] = acc;
            }
            const int inner_end = width - r;
            if (r < inner_end) {
                for (int x = 0; x < r; ++x) {
                    const int rx = std::min(width - 1, x + r);
                    out_row[x] = prefix[rx + 1] / static_cast<float>(rx + 1);
                }
                const float inv_win = 1.0f / static_cast<float>(2 * r + 1);
                for (int x = r; x < inner_end; ++x) {
                    out_row[x] = (prefix[x + r + 1] - prefix[x - r]) * inv_win;
                }
                for (int x = inner_end; x < width; ++x) {
                    const int lx = std::max(0, x - r);
                    out_row[x] = (prefix[width] - prefix[lx]) / static_cast<float>(width - lx);
                }
            } else {
                for (int x = 0; x < width; ++x) {
                    const int lx = std::max(0, x - r);
                    const int rx = std::min(width - 1, x + r);
                    out_row[x] = (prefix[rx + 1] - prefix[lx]) / static_cast<float>(rx - lx + 1);
                }
            }
        }
    });

    optica::parallel_for(0, width, [&](int x0, int x1) {
        std::vector<float> prefix(height + 1, 0.0f);
        for (int x = x0; x < x1; ++x) {
            float acc = 0.0f;
            prefix[0] = 0.0f;
            for (int y = 0; y < height; ++y) {
                acc += tmp[y * width + x];
                prefix[y + 1] = acc;
            }
            const int inner_end = height - r;
            if (r < inner_end) {
                for (int y = 0; y < r; ++y) {
                    const int dy = std::min(height - 1, y + r);
                    dst[y * width + x] = prefix[dy + 1] / static_cast<float>(dy + 1);
                }
                const float inv_win = 1.0f / static_cast<float>(2 * r + 1);
                for (int y = r; y < inner_end; ++y) {
                    dst[y * width + x] = (prefix[y + r + 1] - prefix[y - r]) * inv_win;
                }
                for (int y = inner_end; y < height; ++y) {
                    const int uy = std::max(0, y - r);
                    dst[y * width + x] = (prefix[height] - prefix[uy]) / static_cast<float>(height - uy);
                }
            } else {
                for (int y = 0; y < height; ++y) {
                    const int uy = std::max(0, y - r);
                    const int dy = std::min(height - 1, y + r);
                    dst[y * width + x] = (prefix[dy + 1] - prefix[uy]) / static_cast<float>(dy - uy + 1);
                }
            }
        }
    });
}

/**
 * Memory-optimized guided filter:
 * Reuses scratch buffers in-place (5 full-frame buffers instead of 11 -> 55% lower RAM peak),
 * parallelized and ARM64 NEON vectorized elementwise stages.
 */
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

    std::vector<float> tmp(n);
    std::vector<float> meanI(n);
    std::vector<float> meanP(n);
    std::vector<float> bufA(n); // ii -> meanII -> a -> meanA
    std::vector<float> bufB(n); // ip -> meanIP -> b -> meanB

    optica::parallel_for(0, n, [&](int i0, int i1) {
        int i = i0;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
        for (; i + 4 <= i1; i += 4) {
            const float32x4_t g = vld1q_f32(guide + i);
            const float32x4_t s = vld1q_f32(src + i);
            vst1q_f32(bufA.data() + i, vmulq_f32(g, g));
            vst1q_f32(bufB.data() + i, vmulq_f32(g, s));
        }
#endif
        for (; i < i1; ++i) {
            const float g = guide[i];
            bufA[i] = g * g;
            bufB[i] = g * src[i];
        }
    });

    optica_box_mean(guide, tmp.data(), meanI.data(), width, height, radius);
    optica_box_mean(src, tmp.data(), meanP.data(), width, height, radius);
    optica_box_mean(bufA.data(), tmp.data(), bufA.data(), width, height, radius);
    optica_box_mean(bufB.data(), tmp.data(), bufB.data(), width, height, radius);

    optica::parallel_for(0, n, [&](int i0, int i1) {
        int i = i0;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
        const float32x4_t v_zero = vdupq_n_f32(0.0f);
        const float32x4_t v_eps = vdupq_n_f32(eps);
        for (; i + 4 <= i1; i += 4) {
            const float32x4_t mI = vld1q_f32(meanI.data() + i);
            const float32x4_t mP = vld1q_f32(meanP.data() + i);
            const float32x4_t mII = vld1q_f32(bufA.data() + i);
            const float32x4_t mIP = vld1q_f32(bufB.data() + i);
            const float32x4_t varI = vmaxq_f32(v_zero, vsubq_f32(mII, vmulq_f32(mI, mI)));
            const float32x4_t covIP = vsubq_f32(mIP, vmulq_f32(mI, mP));
            const float32x4_t denom = vaddq_f32(varI, v_eps);
            float32x4_t ak;
#if defined(__aarch64__)
            ak = vdivq_f32(covIP, denom);
#else
            float32x4_t est = vrecpeq_f32(denom);
            est = vmulq_f32(vrecpsq_f32(denom, est), est);
            ak = vmulq_f32(covIP, est);
#endif
            const float32x4_t bk = vsubq_f32(mP, vmulq_f32(ak, mI));
            vst1q_f32(bufA.data() + i, ak);
            vst1q_f32(bufB.data() + i, bk);
        }
#endif
        for (; i < i1; ++i) {
            const float mI = meanI[i];
            const float mP = meanP[i];
            const float varI = std::max(0.0f, bufA[i] - mI * mI);
            const float covIP = bufB[i] - mI * mP;
            const float ak = covIP / (varI + eps);
            bufA[i] = ak;
            bufB[i] = mP - ak * mI;
        }
    });

    optica_box_mean(bufA.data(), tmp.data(), bufA.data(), width, height, radius);
    optica_box_mean(bufB.data(), tmp.data(), bufB.data(), width, height, radius);

    optica::parallel_for(0, n, [&](int i0, int i1) {
        int i = i0;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
        const float32x4_t v_zero = vdupq_n_f32(0.0f);
        const float32x4_t v_one = vdupq_n_f32(1.0f);
        for (; i + 4 <= i1; i += 4) {
            const float32x4_t ma = vld1q_f32(bufA.data() + i);
            const float32x4_t mb = vld1q_f32(bufB.data() + i);
            const float32x4_t g = vld1q_f32(guide + i);
            float32x4_t res = vmlaq_f32(mb, ma, g);
            res = clamp_unit ? vminq_f32(v_one, vmaxq_f32(v_zero, res)) : vmaxq_f32(v_zero, res);
            vst1q_f32(out + i, res);
        }
#endif
        if (clamp_unit) {
            for (; i < i1; ++i) {
                out[i] = optica::clamp01(bufA[i] * guide[i] + bufB[i]);
            }
        } else {
            for (; i < i1; ++i) {
                out[i] = std::max(0.0f, bufA[i] * guide[i] + bufB[i]);
            }
        }
    });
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

void optica_yuv420_to_rgba_rotated(
    const uint8_t* y_ptr,
    int64_t y_cap,
    const uint8_t* u_ptr,
    int64_t u_cap,
    const uint8_t* v_ptr,
    int64_t v_cap,
    int y_row_stride,
    int y_pixel_stride,
    int uv_row_stride,
    int u_pixel_stride,
    int v_pixel_stride,
    int src_w,
    int src_h,
    int rotation_degrees,
    bool mirror_horizontally,
    uint8_t* dst_rgba,
    int dst_w,
    int dst_h,
    int dst_stride
) {
    if (!y_ptr || !u_ptr || !v_ptr || !dst_rgba || src_w < 2 || src_h < 2 || dst_w < 1 || dst_h < 1) {
        return;
    }
    const int rot = ((rotation_degrees % 360) + 360) % 360;
    const int uv_w = src_w / 2;
    const int uv_h = src_h / 2;

    // Fast path: 1:1 unrotated, non-mirrored RGBA output (common on landscape / pre-oriented frames)
    if (rot == 0 && !mirror_horizontally && dst_w == src_w && dst_h == src_h &&
        y_pixel_stride == 1 && u_pixel_stride == v_pixel_stride) {
        const int uv_ps = u_pixel_stride;
        optica::parallel_for(0, dst_h, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                const int64_t y_row_off = static_cast<int64_t>(y) * y_row_stride;
                const int64_t uv_row_off = static_cast<int64_t>(y >> 1) * uv_row_stride;
                uint8_t* drow = dst_rgba + static_cast<size_t>(y) * dst_stride;

                const bool row_safe = (y_row_off + src_w <= y_cap) &&
                    (uv_row_off + static_cast<int64_t>(uv_w - 1) * uv_ps + 1 <= u_cap) &&
                    (uv_row_off + static_cast<int64_t>(uv_w - 1) * uv_ps + 1 <= v_cap);

                if (!row_safe) {
                    for (int x = 0; x < dst_w; ++x) {
                        const int64_t yi = y_row_off + x;
                        const int ux = std::min(x >> 1, uv_w - 1);
                        const int64_t uvi = uv_row_off + static_cast<int64_t>(ux) * uv_ps;
                        const int yv = (yi >= 0 && yi < y_cap) ? y_ptr[yi] : 0;
                        const int uval = (uvi >= 0 && uvi < u_cap) ? u_ptr[uvi] : 128;
                        const int vval = (uvi >= 0 && uvi < v_cap) ? v_ptr[uvi] : 128;
                        yuv_full_range_to_rgba(yv, uval, vval, drow + x * 4);
                    }
                    continue;
                }

                const uint8_t* yrow = y_ptr + y_row_off;
                const uint8_t* urow = u_ptr + uv_row_off;
                const uint8_t* vrow = v_ptr + uv_row_off;
                int x = 0;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
                if (uv_ps == 2) {
                    const uint8x8_t v_alpha = vdup_n_u8(255);
                    const int neon_limit = ((uv_row_off + src_w <= u_cap) && (uv_row_off + src_w <= v_cap))
                        ? src_w
                        : std::max(0, src_w - 16);
                    for (; x + 16 <= neon_limit; x += 16) {
                        const uint8x16_t y16 = vld1q_u8(yrow + x);
                        const uint8x8x2_t u_de = vld2_u8(urow + x);
                        const uint8x8x2_t v_de = vld2_u8(vrow + x);
                        // Duplicate each chroma sample horizontally for pairs of Y pixels
                        const uint8x8x2_t u_dup = vzip_u8(u_de.val[0], u_de.val[0]);
                        const uint8x8x2_t v_dup = vzip_u8(v_de.val[0], v_de.val[0]);

                        const uint8x8_t y_lo = vget_low_u8(y16);
                        const uint8x8_t y_hi = vget_high_u8(y16);

                        auto convert8 = [&](uint8x8_t y8, uint8x8_t u8, uint8x8_t v8, uint8_t* out_p) {
                            const int16x8_t ys = vreinterpretq_s16_u16(vmovl_u8(y8));
                            const int16x8_t us = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(u8)), vdupq_n_s16(128));
                            const int16x8_t vs = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(v8)), vdupq_n_s16(128));

                            const int32x4_t u_lo = vmovl_s16(vget_low_s16(us));
                            const int32x4_t u_hi = vmovl_s16(vget_high_s16(us));
                            const int32x4_t v_lo = vmovl_s16(vget_low_s16(vs));
                            const int32x4_t v_hi = vmovl_s16(vget_high_s16(vs));

                            const int16x4_t r_off_lo = vshrn_n_s32(vmulq_n_s32(v_lo, 359), 8);
                            const int16x4_t r_off_hi = vshrn_n_s32(vmulq_n_s32(v_hi, 359), 8);
                            const int16x4_t g_off_lo = vshrn_n_s32(vaddq_s32(vmulq_n_s32(u_lo, 88), vmulq_n_s32(v_lo, 183)), 8);
                            const int16x4_t g_off_hi = vshrn_n_s32(vaddq_s32(vmulq_n_s32(u_hi, 88), vmulq_n_s32(v_hi, 183)), 8);
                            const int16x4_t b_off_lo = vshrn_n_s32(vmulq_n_s32(u_lo, 454), 8);
                            const int16x4_t b_off_hi = vshrn_n_s32(vmulq_n_s32(u_hi, 454), 8);

                            const int16x8_t r16 = vaddq_s16(ys, vcombine_s16(r_off_lo, r_off_hi));
                            const int16x8_t g16 = vsubq_s16(ys, vcombine_s16(g_off_lo, g_off_hi));
                            const int16x8_t b16 = vaddq_s16(ys, vcombine_s16(b_off_lo, b_off_hi));

                            uint8x8x4_t out_px;
                            out_px.val[0] = vqmovun_s16(r16);
                            out_px.val[1] = vqmovun_s16(g16);
                            out_px.val[2] = vqmovun_s16(b16);
                            out_px.val[3] = v_alpha;
                            vst4_u8(out_p, out_px);
                        };
                        convert8(y_lo, u_dup.val[0], v_dup.val[0], drow + x * 4);
                        convert8(y_hi, u_dup.val[1], v_dup.val[1], drow + (x + 8) * 4);
                    }
                }
#endif
                for (; x + 1 < src_w; x += 2) {
                    const int ux = x >> 1;
                    const int uval = urow[ux * uv_ps];
                    const int vval = vrow[ux * uv_ps];
                    yuv_full_range_to_rgba(yrow[x], uval, vval, drow + x * 4);
                    yuv_full_range_to_rgba(yrow[x + 1], uval, vval, drow + (x + 1) * 4);
                }
                if (x < src_w) {
                    const int ux = std::min(x >> 1, uv_w - 1);
                    yuv_full_range_to_rgba(yrow[x], urow[ux * uv_ps], vrow[ux * uv_ps], drow + x * 4);
                }
            }
        });
        return;
    }

    // General rotated / mirrored / scaled path with exact integer mapping for 1:1 sensor rotations
    const bool exact_rot =
        ((rot == 0 || rot == 180) && dst_w == src_w && dst_h == src_h) ||
        ((rot == 90 || rot == 270) && dst_w == src_h && dst_h == src_w);

    optica::parallel_for(0, dst_h, [&](int dy0, int dy1) {
        for (int dy = dy0; dy < dy1; ++dy) {
            uint8_t* drow = dst_rgba + static_cast<size_t>(dy) * dst_stride;
            if (exact_rot) {
                for (int dx = 0; dx < dst_w; ++dx) {
                    const int mx = mirror_horizontally ? (dst_w - 1 - dx) : dx;
                    int sx = mx;
                    int sy = dy;
                    if (rot == 90) {
                        sx = dy;
                        sy = src_h - 1 - mx;
                    } else if (rot == 180) {
                        sx = src_w - 1 - mx;
                        sy = src_h - 1 - dy;
                    } else if (rot == 270) {
                        sx = src_w - 1 - dy;
                        sy = mx;
                    }
                    const int64_t yi = static_cast<int64_t>(sy) * y_row_stride + static_cast<int64_t>(sx) * y_pixel_stride;
                    const int ux = std::clamp(sx >> 1, 0, uv_w - 1);
                    const int uy = std::clamp(sy >> 1, 0, uv_h - 1);
                    const int64_t ui = static_cast<int64_t>(uy) * uv_row_stride + static_cast<int64_t>(ux) * u_pixel_stride;
                    const int64_t vi = static_cast<int64_t>(uy) * uv_row_stride + static_cast<int64_t>(ux) * v_pixel_stride;
                    const int yv = (yi >= 0 && yi < y_cap) ? y_ptr[yi] : 0;
                    const int uval = (ui >= 0 && ui < u_cap) ? u_ptr[ui] : 128;
                    const int vval = (vi >= 0 && vi < v_cap) ? v_ptr[vi] : 128;
                    yuv_full_range_to_rgba(yv, uval, vval, drow + dx * 4);
                }
            } else {
                const float ny = (dy + 0.5f) / static_cast<float>(dst_h);
                for (int dx = 0; dx < dst_w; ++dx) {
                    float nx = (dx + 0.5f) / static_cast<float>(dst_w);
                    if (mirror_horizontally) nx = 1.0f - nx;
                    float snx = nx, sny = ny;
                    if (rot == 90) {
                        snx = ny;
                        sny = 1.0f - nx;
                    } else if (rot == 180) {
                        snx = 1.0f - nx;
                        sny = 1.0f - ny;
                    } else if (rot == 270) {
                        snx = 1.0f - ny;
                        sny = nx;
                    }
                    const int sx = std::clamp(static_cast<int>(snx * src_w), 0, src_w - 1);
                    const int sy = std::clamp(static_cast<int>(sny * src_h), 0, src_h - 1);
                    const int64_t yi = static_cast<int64_t>(sy) * y_row_stride + static_cast<int64_t>(sx) * y_pixel_stride;
                    const int ux = std::clamp(sx >> 1, 0, uv_w - 1);
                    const int uy = std::clamp(sy >> 1, 0, uv_h - 1);
                    const int64_t ui = static_cast<int64_t>(uy) * uv_row_stride + static_cast<int64_t>(ux) * u_pixel_stride;
                    const int64_t vi = static_cast<int64_t>(uy) * uv_row_stride + static_cast<int64_t>(ux) * v_pixel_stride;
                    const int yv = (yi >= 0 && yi < y_cap) ? y_ptr[yi] : 0;
                    const int uval = (ui >= 0 && ui < u_cap) ? u_ptr[ui] : 128;
                    const int vval = (vi >= 0 && vi < v_cap) ? v_ptr[vi] : 128;
                    yuv_full_range_to_rgba(yv, uval, vval, drow + dx * 4);
                }
            }
        }
    });
}

OPTICA_EXPORT JNIEXPORT jint JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeGetCoreVersion(JNIEnv*, jobject) {
    return 103;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeConvertYuvToRgbaBitmap(
    JNIEnv* env,
    jobject,
    jobject y_buf,
    jobject u_buf,
    jobject v_buf,
    jint y_row_stride,
    jint y_pixel_stride,
    jint uv_row_stride,
    jint u_pixel_stride,
    jint v_pixel_stride,
    jint src_w,
    jint src_h,
    jint rotation_degrees,
    jboolean mirror_horizontally,
    jobject dst_bitmap
) {
    if (!y_buf || !u_buf || !v_buf || !dst_bitmap || src_w < 2 || src_h < 2) return JNI_FALSE;

    const auto* y_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(y_buf));
    const auto* u_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(u_buf));
    const auto* v_ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(v_buf));
    if (!y_ptr || !u_ptr || !v_ptr) return JNI_FALSE;

    const jlong y_cap = env->GetDirectBufferCapacity(y_buf);
    const jlong u_cap = env->GetDirectBufferCapacity(u_buf);
    const jlong v_cap = env->GetDirectBufferCapacity(v_buf);
    if (y_cap <= 0 || u_cap <= 0 || v_cap <= 0) return JNI_FALSE;

    AndroidBitmapInfo dst_info{};
    if (AndroidBitmap_getInfo(env, dst_bitmap, &dst_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (dst_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    void* dst_pix = nullptr;
    if (AndroidBitmap_lockPixels(env, dst_bitmap, &dst_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !dst_pix) {
        return JNI_FALSE;
    }

    optica_yuv420_to_rgba_rotated(
        y_ptr,
        static_cast<int64_t>(y_cap),
        u_ptr,
        static_cast<int64_t>(u_cap),
        v_ptr,
        static_cast<int64_t>(v_cap),
        y_row_stride,
        y_pixel_stride,
        uv_row_stride,
        u_pixel_stride,
        v_pixel_stride,
        src_w,
        src_h,
        rotation_degrees,
        mirror_horizontally == JNI_TRUE,
        static_cast<uint8_t*>(dst_pix),
        static_cast<int>(dst_info.width),
        static_cast<int>(dst_info.height),
        static_cast<int>(dst_info.stride)
    );

    AndroidBitmap_unlockPixels(env, dst_bitmap);
    return JNI_TRUE;
}

} // extern "C"
