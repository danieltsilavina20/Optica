#pragma once

#include <cstdint>
#include <functional>
#include <android/bitmap.h>

#define OPTICA_EXPORT __attribute__((visibility("default")))

extern "C" {

OPTICA_EXPORT const float* optica_srgb_to_linear_lut();
OPTICA_EXPORT const uint8_t* optica_linear_to_srgb_lut();

OPTICA_EXPORT void optica_guided_filter(
    const float* guide,
    const float* src,
    float* out,
    int width,
    int height,
    int radius,
    float eps
);

OPTICA_EXPORT void optica_guided_filter_unclamped(
    const float* guide,
    const float* src,
    float* out,
    int width,
    int height,
    int radius,
    float eps
);

OPTICA_EXPORT void optica_box_mean(
    const float* src,
    float* tmp,
    float* dst,
    int width,
    int height,
    int radius
);

OPTICA_EXPORT void optica_separable_gaussian_3ch(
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
);

OPTICA_EXPORT void optica_detail_enhance_rgba(
    uint8_t* rgba,
    int width,
    int height,
    int stride_bytes,
    float detail_strength,
    float ca_suppress_strength
);

OPTICA_EXPORT void optica_yuv420_to_rgba_rotated(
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
);

} // extern "C"

namespace optica {

OPTICA_EXPORT void parallel_for(int start, int end, const std::function<void(int, int)>& worker);

inline uint8_t clamp_u8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

inline float clamp01(float v) {
    return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
}

inline float smoothstep(float edge0, float edge1, float x) {
    const float denom = (edge1 - edge0) > 1e-5f ? (edge1 - edge0) : 1e-5f;
    const float t = clamp01((x - edge0) / denom);
    return t * t * (3.0f - 2.0f * t);
}

} // namespace optica
