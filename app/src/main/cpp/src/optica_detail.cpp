#include "optica_core.h"

#include <algorithm>
#include <cmath>
#include <jni.h>
#include <vector>

extern "C" {

void optica_detail_enhance_rgba(
    uint8_t* rgba,
    int width,
    int height,
    int stride_bytes,
    float detail_strength,
    float ca_suppress_strength
) {
    if (!rgba || width < 8 || height < 8) return;

    // Step 1: Extract luminance & edge-aware micro-detail + chromatic aberration (purple/green fringe) suppression
    std::vector<float> luma(width * height);
    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = rgba + y * stride_bytes;
            float* lrow = luma.data() + y * width;
            for (int x = 0; x < width; ++x) {
                const int p = x * 4;
                lrow[x] = (77.0f * row[p] + 150.0f * row[p + 1] + 29.0f * row[p + 2]) / 256.0f;
            }
        }
    });

    std::vector<uint8_t> out(static_cast<size_t>(width) * height * 4);
    const float amount = std::clamp(detail_strength, 0.0f, 0.85f);
    const float ca_amt = std::clamp(ca_suppress_strength, 0.0f, 1.0f);

    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* src_row = rgba + y * stride_bytes;
            uint8_t* dst_row = out.data() + static_cast<size_t>(y) * width * 4;
            if (y == 0 || y == height - 1) {
                std::copy(src_row, src_row + width * 4, dst_row);
                continue;
            }

            const uint8_t* row_u = rgba + (y - 1) * stride_bytes;
            const uint8_t* row_d = rgba + (y + 1) * stride_bytes;
            const float* l_u = luma.data() + (y - 1) * width;
            const float* l_c = luma.data() + y * width;
            const float* l_d = luma.data() + (y + 1) * width;

            for (int x = 0; x < width; ++x) {
                const int p = x * 4;
                if (x == 0 || x == width - 1) {
                    dst_row[p] = src_row[p];
                    dst_row[p + 1] = src_row[p + 1];
                    dst_row[p + 2] = src_row[p + 2];
                    dst_row[p + 3] = src_row[p + 3];
                    continue;
                }

                int r = src_row[p];
                int g = src_row[p + 1];
                int b = src_row[p + 2];
                const int a = src_row[p + 3];

                // Chromatic aberration suppression along high-contrast edges
                const float gx = l_c[x + 1] - l_c[x - 1];
                const float gy = l_d[x] - l_u[x];
                const float edge_mag = std::abs(gx) + std::abs(gy);
                if (ca_amt > 0.01f && edge_mag > 32.0f) {
                    const int rg_c = r - g;
                    const int bg_c = b - g;
                    const int rg_avg = (
                        (src_row[(x - 1) * 4] - src_row[(x - 1) * 4 + 1]) +
                        (src_row[(x + 1) * 4] - src_row[(x + 1) * 4 + 1]) +
                        (row_u[p] - row_u[p + 1]) +
                        (row_d[p] - row_d[p + 1])
                    ) / 4;
                    const int bg_avg = (
                        (src_row[(x - 1) * 4 + 2] - src_row[(x - 1) * 4 + 1]) +
                        (src_row[(x + 1) * 4 + 2] - src_row[(x + 1) * 4 + 1]) +
                        (row_u[p + 2] - row_u[p + 1]) +
                        (row_d[p + 2] - row_d[p + 1])
                    ) / 4;

                    // Suppress purple/magenta (high R+B, low G) or green edge fringe spikes
                    const int fringe_rg = rg_c - rg_avg;
                    const int fringe_bg = bg_c - bg_avg;
                    if (std::abs(fringe_rg) > 10 || std::abs(fringe_bg) > 10) {
                        r = static_cast<int>(std::lround(r - fringe_rg * 0.55f * ca_amt));
                        b = static_cast<int>(std::lround(b - fringe_bg * 0.55f * ca_amt));
                    }
                }

                // Anisotropic edge-directed micro-contrast (skips flat noise floor < 8 luma delta)
                const float l_center = l_c[x];
                const float l_blur = (
                    l_c[x - 1] + l_c[x + 1] + l_u[x] + l_d[x] +
                    0.5f * (l_u[x - 1] + l_u[x + 1] + l_d[x - 1] + l_d[x + 1])
                ) / 6.0f;

                const float high_freq = l_center - l_blur;
                const float abs_hf = std::abs(high_freq);
                if (amount > 0.01f && abs_hf > 2.8f) {
                    // Soft overshoot limiter avoids haloing around bright edges
                    const float edge_mask = std::clamp((abs_hf - 2.8f) / 14.0f, 0.0f, 1.0f);
                    const float delta = std::clamp(high_freq * amount * edge_mask, -22.0f, 22.0f);
                    r = static_cast<int>(std::lround(r + delta));
                    g = static_cast<int>(std::lround(g + delta));
                    b = static_cast<int>(std::lround(b + delta));
                }

                dst_row[p] = optica::clamp_u8(r);
                dst_row[p + 1] = optica::clamp_u8(g);
                dst_row[p + 2] = optica::clamp_u8(b);
                dst_row[p + 3] = static_cast<uint8_t>(a);
            }
        }
    });

    optica::parallel_for(0, height, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* src = out.data() + static_cast<size_t>(y) * width * 4;
            uint8_t* dst = rgba + y * stride_bytes;
            std::copy(src, src + width * 4, dst);
        }
    });
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeEnhanceDetailBitmap(
    JNIEnv* env,
    jobject,
    jobject bitmap,
    jfloat detail_strength,
    jfloat ca_suppress_strength
) {
    if (!bitmap) return JNI_FALSE;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return JNI_FALSE;
    }

    optica_detail_enhance_rgba(
        static_cast<uint8_t*>(pixels),
        static_cast<int>(info.width),
        static_cast<int>(info.height),
        static_cast<int>(info.stride),
        detail_strength,
        ca_suppress_strength
    );

    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

} // extern "C"
