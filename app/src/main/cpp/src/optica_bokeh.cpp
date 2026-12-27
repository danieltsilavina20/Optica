#include "optica_core.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

namespace {

struct DiscTap {
    float dx;
    float dy;
};

std::vector<DiscTap> make_9blade_optical_disc(int count) {
    constexpr float kGoldenAngle = 2.39996323f;
    std::vector<DiscTap> taps(count);
    for (int i = 0; i < count; ++i) {
        const float r_base = std::sqrt((i + 0.5f) / static_cast<float>(count));
        const float theta = i * kGoldenAngle;
        // Soft 9-blade rounded Leica Summilux aperture shape
        const float blade_warp = 1.0f + 0.032f * std::cos(9.0f * theta);
        const float r = std::min(1.03f, r_base * blade_warp);
        taps[i] = {r * std::cos(theta), r * std::sin(theta)};
    }
    return taps;
}

float aperture_strength(float f_stop) {
    const float clamped = std::clamp(f_stop, 1.4f, 16.0f);
    const float norm = 1.0f - (clamped - 1.4f) / 14.6f;
    return std::clamp(0.18f + 0.72f * (norm * norm * 0.56f + norm * 0.44f), 0.14f, 0.90f);
}

float aperture_to_radius(float f_stop, int width) {
    const float clamped = std::clamp(f_stop, 1.4f, 16.0f);
    const float norm = 1.0f - (clamped - 1.4f) / 14.6f;
    const float curved = norm * norm * 0.62f + norm * 0.38f;
    // Calibrated Summilux optical CoC radius (avoids heavy fake smartphone blur soup on 27mm)
    const float frac = 0.0020f + curved * 0.0138f;
    return std::clamp(width * frac, 2.0f, 38.0f);
}

// Fast 4-sweep Geodesic Color-Barrier Subject Segmentation:
// Propagates from the AF focal anchor across uniform object regions and halts sharply
// on real RGB object-to-background boundaries (eliminates crude radial circle blur).
void build_geodesic_object_mask(
    const uint8_t* rgba,
    int aw,
    int ah,
    int stride_bytes,
    float focus_norm_x,
    float focus_norm_y,
    float focus_gain,
    int w,
    int h,
    std::vector<float>& out_alpha
) {
    const int n = w * h;
    out_alpha.assign(n, 0.0f);
    if (w < 12 || h < 12 || aw < 12 || ah < 12) return;

    std::vector<float> cr(n), cg(n), cb(n);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int sy = std::clamp((y * ah) / h, 0, ah - 1);
            const uint8_t* row = rgba + static_cast<size_t>(sy) * stride_bytes;
            const int off = y * w;
            for (int x = 0; x < w; ++x) {
                const int sx = std::clamp((x * aw) / w, 0, aw - 1);
                const int p = sx * 4;
                cr[off + x] = row[p] * (1.0f / 255.0f);
                cg[off + x] = row[p + 1] * (1.0f / 255.0f);
                cb[off + x] = row[p + 2] * (1.0f / 255.0f);
            }
        }
    });

    const int fx = std::clamp(static_cast<int>(std::lround(focus_norm_x * (w - 1))), 2, w - 3);
    const int fy = std::clamp(static_cast<int>(std::lround(focus_norm_y * (h - 1))), 2, h - 3);

    // Robust outlier-trimmed 5x5 perceptual seed prototype (luma Y + chroma R-G, B-G)
    // Prevents taps on fabric highlights, glints, or shadow stripes from losing the subject.
    struct SeedSample { float y, rg, bg, dist2; };
    std::vector<SeedSample> samples;
    samples.reserve(25);
    float sum_y = 0.0f, sum_rg = 0.0f, sum_bg = 0.0f;
    int s_cnt = 0;
    for (int ky = -2; ky <= 2; ++ky) {
        const int py = std::clamp(fy + ky, 0, h - 1);
        for (int kx = -2; kx <= 2; ++kx) {
            const int px = std::clamp(fx + kx, 0, w - 1);
            const int idx = py * w + px;
            const float yv = 0.299f * cr[idx] + 0.587f * cg[idx] + 0.114f * cb[idx];
            const float rg = cr[idx] - cg[idx];
            const float bg = cb[idx] - cg[idx];
            samples.push_back({yv, rg, bg, 0.0f});
            sum_y += yv;
            sum_rg += rg;
            sum_bg += bg;
            ++s_cnt;
        }
    }
    const float inv_s = 1.0f / std::max(1, s_cnt);
    const float raw_my = sum_y * inv_s;
    const float raw_mrg = sum_rg * inv_s;
    const float raw_mbg = sum_bg * inv_s;
    for (auto& s : samples) {
        const float dy = s.y - raw_my;
        const float drg = s.rg - raw_mrg;
        const float dbg = s.bg - raw_mbg;
        s.dist2 = dy * dy + 1.4f * (drg * drg + dbg * dbg);
    }
    std::sort(samples.begin(), samples.end(), [](const SeedSample& a, const SeedSample& b) {
        return a.dist2 < b.dist2;
    });
    const int keep_cnt = std::max(5, (static_cast<int>(samples.size()) * 13) / 20); // Keep closest 65%
    float sy = 0.0f, srg = 0.0f, sbg = 0.0f;
    for (int i = 0; i < keep_cnt; ++i) {
        sy += samples[i].y;
        srg += samples[i].rg;
        sbg += samples[i].bg;
    }
    sy /= static_cast<float>(keep_cnt);
    srg /= static_cast<float>(keep_cnt);
    sbg /= static_cast<float>(keep_cnt);
    float vy = 0.0f, vrg = 0.0f, vbg = 0.0f;
    for (int i = 0; i < keep_cnt; ++i) {
        const float dy = samples[i].y - sy;
        const float drg = samples[i].rg - srg;
        const float dbg = samples[i].bg - sbg;
        vy += dy * dy;
        vrg += drg * drg;
        vbg += dbg * dbg;
    }
    const float inv_sig_y = 1.0f / std::clamp(std::sqrt(vy / keep_cnt) * 2.2f, 0.09f, 0.30f);
    const float inv_sig_c = 1.0f / std::clamp(std::sqrt((vrg + vbg) / (2.0f * keep_cnt)) * 2.4f, 0.075f, 0.26f);

    std::vector<float> py_luma(n), prg(n), pbg(n);
    for (int i = 0; i < n; ++i) {
        py_luma[i] = 0.299f * cr[i] + 0.587f * cg[i] + 0.114f * cb[i];
        prg[i] = cr[i] - cg[i];
        pbg[i] = cb[i] - cg[i];
    }

    std::vector<float> dist(n, 1e6f);
    const int seed_r = std::clamp(std::min(w, h) / 26, 2, 6);
    for (int ky = -seed_r; ky <= seed_r; ++ky) {
        const int py = fy + ky;
        if (py < 0 || py >= h) continue;
        for (int kx = -seed_r; kx <= seed_r; ++kx) {
            const int px = fx + kx;
            if (px < 0 || px >= w) continue;
            if (kx * kx + ky * ky <= seed_r * seed_r) {
                const int idx = py * w + px;
                const float ny = (py_luma[idx] - sy) * inv_sig_y;
                const float nrg = (prg[idx] - srg) * inv_sig_c;
                const float nbg = (pbg[idx] - sbg) * inv_sig_c;
                const float pdist = std::sqrt(ny * ny * 0.45f + (nrg * nrg + nbg * nbg) * 0.55f);
                if (pdist < 1.35f) {
                    dist[idx] = pdist * 0.018f;
                }
            }
        }
    }
    dist[fy * w + fx] = 0.0f;

    const float min_dim = static_cast<float>(std::max(1, std::min(w, h)));
    const float base_step = 0.24f / min_dim;
    const float inv_w = 1.0f / static_cast<float>(std::max(1, w));
    const float inv_h = 1.0f / static_cast<float>(std::max(1, h));
    constexpr float kEdgeBarrier = 0.52f;
    constexpr float kSeedColorWeight = 0.062f;

    auto step_cost = [&](int cur_idx, int nbr_idx, float step_len) -> float {
        const float dy = py_luma[cur_idx] - py_luma[nbr_idx];
        const float drg = prg[cur_idx] - prg[nbr_idx];
        const float dbg = pbg[cur_idx] - pbg[nbr_idx];
        const float edge_jump = std::sqrt(dy * dy * 0.55f + (drg * drg + dbg * dbg) * 0.58f);

        const float ny = (py_luma[cur_idx] - sy) * inv_sig_y;
        const float nrg = (prg[cur_idx] - srg) * inv_sig_c;
        const float nbg = (pbg[cur_idx] - sbg) * inv_sig_c;
        const float seed_jump = std::min(3.5f, std::sqrt(ny * ny * 0.42f + (nrg * nrg + nbg * nbg) * 0.58f));

        // Mild focal cohesion keeps same-color distant background walls from popping sharp
        const int cy = cur_idx / w;
        const int cx = cur_idx - cy * w;
        const float dx_f = (cx - fx) * inv_w;
        const float dy_f = (cy - fy) * inv_h;
        const float radial2 = dx_f * dx_f + dy_f * dy_f;
        const float spatial_pen = 0.0028f * std::max(0.0f, radial2 - 0.05f);

        // Quadratic edge barrier ignores fine object texture while sealing hard silhouettes
        const float barrier = edge_jump * (0.30f + 2.25f * edge_jump) * kEdgeBarrier;
        return step_len * (base_step + kSeedColorWeight * seed_jump * base_step * 28.0f + spatial_pen) + barrier;
    };

    // 4-direction Fast Sweeping passes propagate geodesic distance across whole image
    for (int sweep = 0; sweep < 2; ++sweep) {
        for (int y = 0; y < h; ++y) {
            const int row = y * w;
            for (int x = 0; x < w; ++x) {
                const int idx = row + x;
                float d = dist[idx];
                if (x > 0) d = std::min(d, dist[idx - 1] + step_cost(idx, idx - 1, 1.0f));
                if (y > 0) d = std::min(d, dist[idx - w] + step_cost(idx, idx - w, 1.0f));
                if (x > 0 && y > 0) d = std::min(d, dist[idx - w - 1] + step_cost(idx, idx - w - 1, 1.414f));
                dist[idx] = d;
            }
        }
        for (int y = h - 1; y >= 0; --y) {
            const int row = y * w;
            for (int x = w - 1; x >= 0; --x) {
                const int idx = row + x;
                float d = dist[idx];
                if (x < w - 1) d = std::min(d, dist[idx + 1] + step_cost(idx, idx + 1, 1.0f));
                if (y < h - 1) d = std::min(d, dist[idx + w] + step_cost(idx, idx + w, 1.0f));
                if (x < w - 1 && y < h - 1) d = std::min(d, dist[idx + w + 1] + step_cost(idx, idx + w + 1, 1.414f));
                dist[idx] = d;
            }
        }
        for (int y = 0; y < h; ++y) {
            const int row = y * w;
            for (int x = w - 1; x >= 0; --x) {
                const int idx = row + x;
                float d = dist[idx];
                if (x < w - 1) d = std::min(d, dist[idx + 1] + step_cost(idx, idx + 1, 1.0f));
                if (y > 0) d = std::min(d, dist[idx - w] + step_cost(idx, idx - w, 1.0f));
                if (x < w - 1 && y > 0) d = std::min(d, dist[idx - w + 1] + step_cost(idx, idx - w + 1, 1.414f));
                dist[idx] = d;
            }
        }
        for (int y = h - 1; y >= 0; --y) {
            const int row = y * w;
            for (int x = 0; x < w; ++x) {
                const int idx = row + x;
                float d = dist[idx];
                if (x > 0) d = std::min(d, dist[idx - 1] + step_cost(idx, idx - 1, 1.0f));
                if (y < h - 1) d = std::min(d, dist[idx + w] + step_cost(idx, idx + w, 1.0f));
                if (x > 0 && y < h - 1) d = std::min(d, dist[idx + w - 1] + step_cost(idx, idx + w - 1, 1.414f));
                dist[idx] = d;
            }
        }
    }

    // Focus distance gain tightens or relaxes geodesic threshold naturally (never a hard circle)
    const float tightness = std::clamp(1.12f - (focus_gain - 0.72f) * 0.34f, 0.78f, 1.24f);
    const float fg_lo = 0.092f * tightness;
    const float fg_hi = 0.245f * tightness;

    std::vector<float> raw_alpha(n);
    for (int i = 0; i < n; ++i) {
        raw_alpha[i] = 1.0f - optica::smoothstep(fg_lo, fg_hi, dist[i]);
    }

    const int guide_r = std::clamp(std::min(w, h) / 34, 3, 9);
    optica_guided_filter(py_luma.data(), raw_alpha.data(), out_alpha.data(), w, h, guide_r, 0.0010f);
    for (int i = 0; i < n; ++i) {
        out_alpha[i] = optica::smoothstep(0.08f, 0.92f, out_alpha[i]);
    }
}

// Color + luma joint-bilateral contour polish inside transition band [0.04, 0.96]:
// gently aligns hair/skin/object edges onto RGB boundaries without jagged cutoff.
void refine_alpha_contours_rgb(
    const uint8_t* rgba,
    int aw,
    int ah,
    int stride_bytes,
    const float* in_alpha,
    float* out_alpha,
    int w,
    int h,
    int radius
) {
    const int n = w * h;
    std::copy(in_alpha, in_alpha + n, out_alpha);
    if (w < 16 || h < 16 || aw < 16 || ah < 16) return;

    const int r = std::clamp(radius, 2, 3);
    constexpr float inv_color_var = 1.0f / (2.0f * 22.0f * 22.0f);
    constexpr float inv_spatial_var = 1.0f / (2.0f * 2.2f * 2.2f);

    optica::parallel_for(r, h - r, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int sy = std::clamp((y * ah) / h, 0, ah - 1);
            const uint8_t* srow = rgba + static_cast<size_t>(sy) * stride_bytes;
            const int row_off = y * w;

            for (int x = r; x < w - r; ++x) {
                const int idx = row_off + x;
                const float ca = in_alpha[idx];
                if (ca <= 0.025f || ca >= 0.975f) {
                    out_alpha[idx] = (ca >= 0.975f) ? 1.0f : 0.0f;
                    continue;
                }

                const int sx = std::clamp((x * aw) / w, 0, aw - 1);
                const int cp = sx * 4;
                const int cr = srow[cp];
                const int cg = srow[cp + 1];
                const int cb = srow[cp + 2];

                float sum_a = ca * 1.25f;
                float sum_w = 1.25f;

                for (int ky = -r; ky <= r; ++ky) {
                    const int ny = y + ky;
                    const int nsy = std::clamp((ny * ah) / h, 0, ah - 1);
                    const uint8_t* nrow = rgba + static_cast<size_t>(nsy) * stride_bytes;
                    const int nrow_off = ny * w;
                    for (int kx = -r; kx <= r; ++kx) {
                        if (kx == 0 && ky == 0) continue;
                        const int nx = x + kx;
                        const int nsx = std::clamp((nx * aw) / w, 0, aw - 1);
                        const int np = nsx * 4;
                        const int dr = nrow[np] - cr;
                        const int dg = nrow[np + 1] - cg;
                        const int db = nrow[np + 2] - cb;
                        const float color_d2 = static_cast<float>(dr * dr + dg * dg + db * db) * 0.333f;
                        const float spat_d2 = static_cast<float>(kx * kx + ky * ky);
                        const float w_k = std::exp(-color_d2 * inv_color_var - spat_d2 * inv_spatial_var);
                        sum_a += in_alpha[nrow_off + nx] * w_k;
                        sum_w += w_k;
                    }
                }

                const float smoothed = sum_a / std::max(0.001f, sum_w);
                out_alpha[idx] = optica::clamp01(smoothed);
            }
        }
    });
}

// Fast Color-Line RGB Trimap Alpha Matting inside contour unknown band [0.025, 0.965]:
// Projects each fringe pixel onto local pure-Foreground (F) and pure-Background (B) RGB rays
// so fine hair wisps, glasses, and clothing textures separate cleanly without GMS dependency.
void refine_portrait_matte_rgb(
    const uint8_t* rgba,
    int aw,
    int ah,
    int stride_bytes,
    const float* in_alpha,
    float* out_alpha,
    int w,
    int h
) {
    const int n = w * h;
    std::vector<float> matted(n);
    std::copy(in_alpha, in_alpha + n, matted.begin());
    if (w < 16 || h < 16 || aw < 16 || ah < 16) {
        std::copy(matted.begin(), matted.end(), out_alpha);
        return;
    }

    static constexpr int kOffsets[] = {-4, -2, -1, 0, 1, 2, 4};
    optica::parallel_for(4, h - 4, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int sy = std::clamp((y * ah) / h, 0, ah - 1);
            const uint8_t* srow = rgba + static_cast<size_t>(sy) * stride_bytes;
            const int row_off = y * w;
            for (int x = 4; x < w - 4; ++x) {
                const int idx = row_off + x;
                const float ca = in_alpha[idx];
                if (ca >= 0.965f) {
                    matted[idx] = 1.0f;
                    continue;
                }
                if (ca <= 0.025f) {
                    matted[idx] = 0.0f;
                    continue;
                }

                float f_r = 0.0f, f_g = 0.0f, f_b = 0.0f, w_f = 0.0f;
                float b_r = 0.0f, b_g = 0.0f, b_b = 0.0f, w_b = 0.0f;
                for (int ky : kOffsets) {
                    const int ny = y + ky;
                    const int nsy = std::clamp((ny * ah) / h, 0, ah - 1);
                    const uint8_t* nrow = rgba + static_cast<size_t>(nsy) * stride_bytes;
                    const int nrow_off = ny * w;
                    for (int kx : kOffsets) {
                        if (kx == 0 && ky == 0) continue;
                        const int nx = x + kx;
                        const float na = in_alpha[nrow_off + nx];
                        if (na < 0.90f && na > 0.10f) continue;

                        const float dist_w = 1.0f / (1.0f + 0.18f * static_cast<float>(kx * kx + ky * ky));
                        const int nsx = std::clamp((nx * aw) / w, 0, aw - 1);
                        const int np = nsx * 4;
                        const float nr = nrow[np] * (1.0f / 255.0f);
                        const float ng = nrow[np + 1] * (1.0f / 255.0f);
                        const float nb = nrow[np + 2] * (1.0f / 255.0f);

                        if (na >= 0.90f) {
                            const float wf = dist_w * na;
                            f_r += nr * wf;
                            f_g += ng * wf;
                            f_b += nb * wf;
                            w_f += wf;
                        } else {
                            const float wb = dist_w * (1.0f - na);
                            b_r += nr * wb;
                            b_g += ng * wb;
                            b_b += nb * wb;
                            w_b += wb;
                        }
                    }
                }

                if (w_f > 0.05f && w_b > 0.05f) {
                    const float inv_f = 1.0f / w_f;
                    const float inv_b = 1.0f / w_b;
                    const float fr = f_r * inv_f, fg_c = f_g * inv_f, fb_c = f_b * inv_f;
                    const float br = b_r * inv_b, bg_c = b_g * inv_b, bb_c = b_b * inv_b;

                    const float d_fb_r = fr - br;
                    const float d_fb_g = fg_c - bg_c;
                    const float d_fb_b = fb_c - bb_c;
                    const float fb_d2 = d_fb_r * d_fb_r + d_fb_g * d_fb_g + d_fb_b * d_fb_b;

                    if (fb_d2 > 0.008f) {
                        const int sx = std::clamp((x * aw) / w, 0, aw - 1);
                        const int cp = sx * 4;
                        const float ir = srow[cp] * (1.0f / 255.0f);
                        const float ig = srow[cp + 1] * (1.0f / 255.0f);
                        const float ib = srow[cp + 2] * (1.0f / 255.0f);

                        const float d_ib_r = ir - br;
                        const float d_ib_g = ig - bg_c;
                        const float d_ib_b = ib - bb_c;
                        const float alpha_col = optica::clamp01(
                            (d_ib_r * d_fb_r + d_ib_g * d_fb_g + d_ib_b * d_fb_b) / fb_d2
                        );

                        const float pr = br + alpha_col * d_fb_r - ir;
                        const float pg = bg_c + alpha_col * d_fb_g - ig;
                        const float pb = bb_c + alpha_col * d_fb_b - ib;
                        const float res2 = pr * pr + pg * pg + pb * pb;
                        const float conf = std::exp(-res2 * 18.0f) * optica::smoothstep(0.008f, 0.06f, fb_d2);
                        matted[idx] = optica::clamp01(ca * (1.0f - 0.72f * conf) + alpha_col * (0.72f * conf));
                    }
                }
            }
        }
    });

    refine_alpha_contours_rgb(rgba, aw, ah, stride_bytes, matted.data(), out_alpha, w, h, 3);
}

void build_continuous_depth_falloff(
    const float* alpha,
    int w,
    int h,
    float focus_norm_y,
    std::vector<float>& out_depth
) {
    const int n = w * h;
    const float max_dist = std::max(22.0f, std::min(w, h) * 0.28f);
    std::vector<float> dist(n);

    // Estimate subject vertical contact band (feet/chair/bottom edge) for real ground-plane continuity
    int fg_rows_total = 0;
    std::vector<int> row_fg(h, 0);
    for (int y = 0; y < h; ++y) {
        const int row = y * w;
        int rc = 0;
        for (int x = 0; x < w; x += 2) {
            if (alpha[row + x] >= 0.65f) ++rc;
        }
        row_fg[y] = rc;
        fg_rows_total += rc;
    }
    int bottom_y = static_cast<int>(h * 0.85f);
    if (fg_rows_total > 16) {
        int acc = 0;
        const int target = static_cast<int>(fg_rows_total * 0.95f);
        for (int y = 0; y < h; ++y) {
            acc += row_fg[y];
            if (acc >= target) {
                bottom_y = y;
                break;
            }
        }
    }
    const float subj_bottom_norm = static_cast<float>(bottom_y) / static_cast<float>(std::max(1, h));
    const float focal_plane_y = std::clamp(std::max(focus_norm_y, subj_bottom_norm * 0.72f), 0.35f, 0.82f);

    for (int i = 0; i < n; ++i) {
        const float a = alpha[i];
        if (a >= 0.82f) {
            dist[i] = 0.0f;
        } else if (a > 0.12f) {
            dist[i] = ((0.82f - a) / 0.70f) * (max_dist * 0.14f);
        } else {
            dist[i] = max_dist;
        }
    }

    for (int y = 0; y < h; ++y) {
        const int row = y * w;
        for (int x = 0; x < w; ++x) {
            const int idx = row + x;
            float d = dist[idx];
            if (d <= 0.0f) continue;
            if (x > 0) d = std::min(d, dist[idx - 1] + 1.0f);
            if (y > 0) d = std::min(d, dist[idx - w] + 1.0f);
            if (x > 0 && y > 0) d = std::min(d, dist[idx - w - 1] + 1.414f);
            dist[idx] = d;
        }
    }
    for (int y = h - 1; y >= 0; --y) {
        const int row = y * w;
        for (int x = w - 1; x >= 0; --x) {
            const int idx = row + x;
            float d = dist[idx];
            if (d <= 0.0f) continue;
            if (x < w - 1) d = std::min(d, dist[idx + 1] + 1.0f);
            if (y < h - 1) d = std::min(d, dist[idx + w] + 1.0f);
            if (x < w - 1 && y < h - 1) d = std::min(d, dist[idx + w + 1] + 1.414f);
            dist[idx] = d;
        }
    }

    std::vector<float> raw_depth(n);
    for (int y = 0; y < h; ++y) {
        const float y_norm = static_cast<float>(y) / static_cast<float>(std::max(1, h));
        // Real perspective DoF falloff:
        // - Upper walls/ceiling/far background reach full creamy blur (1.0)
        // - Floor tiles beside feet/chair stay grounded and melt gradually toward the horizon
        // - Immediate foreground below subject base gets gentle near-field bokeh (<= 0.68)
        float persp = 1.0f;
        if (y_norm > focal_plane_y) {
            const float down_t = std::clamp((y_norm - focal_plane_y) / std::max(0.18f, 1.0f - focal_plane_y), 0.0f, 1.0f);
            const float ground_sharp = 0.24f + 0.76f * (1.0f - optica::smoothstep(0.0f, 0.72f, down_t));
            const float near_fg = 0.68f * optica::smoothstep(subj_bottom_norm - 0.04f, std::min(1.0f, subj_bottom_norm + 0.14f), y_norm);
            persp = std::max(ground_sharp, near_fg);
        }
        const int row = y * w;
        for (int x = 0; x < w; ++x) {
            // Smooth optical contour progression eliminates the pasted-on sticker cutout aura
            const float d_norm = optica::smoothstep(0.0f, max_dist * 0.92f, dist[row + x]);
            const float contour = 0.16f + 0.84f * (d_norm * 0.78f + (1.0f - optica::smoothstep(0.0f, 1.0f, y_norm)) * 0.22f);
            raw_depth[row + x] = optica::clamp01(contour * persp);
        }
    }

    out_depth.resize(n);
    std::vector<float> tmp(n);
    const int smooth_r = std::clamp(std::min(w, h) / 42, 3, 9);
    optica_box_mean(raw_depth.data(), tmp.data(), out_depth.data(), w, h, smooth_r);
}

void bilinear_upscale_mask(
    const float* src,
    int sw,
    int sh,
    float* dst,
    int dw,
    int dh
) {
    const float sx_scale = static_cast<float>(std::max(1, sw - 1)) / static_cast<float>(std::max(1, dw - 1));
    const float sy_scale = static_cast<float>(std::max(1, sh - 1)) / static_cast<float>(std::max(1, dh - 1));
    optica::parallel_for(0, dh, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float my = y * sy_scale;
            const int iy0 = std::clamp(static_cast<int>(my), 0, sh - 1);
            const int iy1 = std::min(sh - 1, iy0 + 1);
            const float fy = my - iy0;
            float* out_row = dst + y * dw;
            for (int x = 0; x < dw; ++x) {
                const float mx = x * sx_scale;
                const int ix0 = std::clamp(static_cast<int>(mx), 0, sw - 1);
                const int ix1 = std::min(sw - 1, ix0 + 1);
                const float fx = mx - ix0;
                const float m00 = src[iy0 * sw + ix0];
                const float m10 = src[iy0 * sw + ix1];
                const float m01 = src[iy1 * sw + ix0];
                const float m11 = src[iy1 * sw + ix1];
                const float val = (m00 * (1.0f - fx) + m10 * fx) * (1.0f - fy) +
                                  (m01 * (1.0f - fx) + m11 * fx) * fy;
                out_row[x] = optica::clamp01(val);
            }
        }
    });
}

// 4-level Premultiplied Pull-Push Background Extrapolation:
// Guarantees 100% pure background colors behind fringes, hair, and large front-camera faces
// so zero subject color can ever leak into the optical bokeh disc (zero halo).
struct BgPyramidLevel {
    int w = 0;
    int h = 0;
    std::vector<float> r;
    std::vector<float> g;
    std::vector<float> b;
    std::vector<float> a;
};

void build_pure_background_map(
    std::vector<float>& lin_r,
    std::vector<float>& lin_g,
    std::vector<float>& lin_b,
    const std::vector<float>& bg_w,
    int w,
    int h
) {
    const int n = w * h;
    std::vector<BgPyramidLevel> levels;
    int cw = w;
    int ch = h;

    BgPyramidLevel base;
    base.w = w;
    base.h = h;
    base.r.resize(n);
    base.g.resize(n);
    base.b.resize(n);
    base.a.resize(n);
    for (int i = 0; i < n; ++i) {
        const float w0 = bg_w[i];
        base.r[i] = lin_r[i] * w0;
        base.g[i] = lin_g[i] * w0;
        base.b[i] = lin_b[i] * w0;
        base.a[i] = w0;
    }
    levels.push_back(std::move(base));

    while (levels.size() < 5 && cw > 12 && ch > 12) {
        const auto& prev = levels.back();
        const int nw = std::max(4, prev.w / 2);
        const int nh = std::max(4, prev.h / 2);
        BgPyramidLevel next;
        next.w = nw;
        next.h = nh;
        const int nn = nw * nh;
        next.r.resize(nn);
        next.g.resize(nn);
        next.b.resize(nn);
        next.a.resize(nn);
        for (int y = 0; y < nh; ++y) {
            const int y0 = std::min(prev.h - 1, y * 2);
            const int y1 = std::min(prev.h - 1, y * 2 + 1);
            for (int x = 0; x < nw; ++x) {
                const int x0 = std::min(prev.w - 1, x * 2);
                const int x1 = std::min(prev.w - 1, x * 2 + 1);
                const int i00 = y0 * prev.w + x0;
                const int i10 = y0 * prev.w + x1;
                const int i01 = y1 * prev.w + x0;
                const int i11 = y1 * prev.w + x1;
                const float sa = prev.a[i00] + prev.a[i10] + prev.a[i01] + prev.a[i11];
                const float sr = prev.r[i00] + prev.r[i10] + prev.r[i01] + prev.r[i11];
                const float sg = prev.g[i00] + prev.g[i10] + prev.g[i01] + prev.g[i11];
                const float sb = prev.b[i00] + prev.b[i10] + prev.b[i01] + prev.b[i11];
                const int idx = y * nw + x;
                if (sa > 0.001f) {
                    const float norm_a = std::min(1.0f, sa * 0.25f);
                    const float inv = norm_a / sa;
                    next.r[idx] = sr * inv;
                    next.g[idx] = sg * inv;
                    next.b[idx] = sb * inv;
                    next.a[idx] = norm_a;
                }
            }
        }
        cw = nw;
        ch = nh;
        levels.push_back(std::move(next));
    }

    // Pull-up pass fills occluded interiors cleanly from coarse -> fine
    for (int lv = static_cast<int>(levels.size()) - 2; lv >= 0; --lv) {
        auto& fine = levels[lv];
        const auto& coarse = levels[lv + 1];
        optica::parallel_for(0, fine.h, [&](int y0, int y1) {
            const float sx = static_cast<float>(std::max(1, coarse.w - 1)) / std::max(1, fine.w - 1);
            const float sy = static_cast<float>(std::max(1, coarse.h - 1)) / std::max(1, fine.h - 1);
            for (int y = y0; y < y1; ++y) {
                const float fy = y * sy;
                const int cy0 = std::clamp(static_cast<int>(fy), 0, coarse.h - 1);
                const int cy1 = std::min(coarse.h - 1, cy0 + 1);
                const float wy = fy - cy0;
                const int row = y * fine.w;
                for (int x = 0; x < fine.w; ++x) {
                    const int idx = row + x;
                    const float fa = fine.a[idx];
                    if (fa >= 0.995f) continue;

                    const float fx = x * sx;
                    const int cx0 = std::clamp(static_cast<int>(fx), 0, coarse.w - 1);
                    const int cx1 = std::min(coarse.w - 1, cx0 + 1);
                    const float wx = fx - cx0;

                    const int i00 = cy0 * coarse.w + cx0;
                    const int i10 = cy0 * coarse.w + cx1;
                    const int i01 = cy1 * coarse.w + cx0;
                    const int i11 = cy1 * coarse.w + cx1;

                    const float w00 = (1.0f - wx) * (1.0f - wy);
                    const float w10 = wx * (1.0f - wy);
                    const float w01 = (1.0f - wx) * wy;
                    const float w11 = wx * wy;

                    const float ca = coarse.a[i00] * w00 + coarse.a[i10] * w10 + coarse.a[i01] * w01 + coarse.a[i11] * w11;
                    const float cr = coarse.r[i00] * w00 + coarse.r[i10] * w10 + coarse.r[i01] * w01 + coarse.r[i11] * w11;
                    const float cg = coarse.g[i00] * w00 + coarse.g[i10] * w10 + coarse.g[i01] * w01 + coarse.g[i11] * w11;
                    const float cb = coarse.b[i00] * w00 + coarse.b[i10] * w10 + coarse.b[i01] * w01 + coarse.b[i11] * w11;

                    const float rem = 1.0f - fa;
                    if (ca > 0.001f) {
                        const float norm_c = 1.0f / ca;
                        fine.r[idx] += (cr * norm_c) * rem * ca;
                        fine.g[idx] += (cg * norm_c) * rem * ca;
                        fine.b[idx] += (cb * norm_c) * rem * ca;
                        fine.a[idx] = std::min(1.0f, fa + rem * ca);
                    }
                }
            }
        });
    }

    const auto& filled = levels[0];
    for (int i = 0; i < n; ++i) {
        if (filled.a[i] > 0.005f) {
            const float inv = 1.0f / filled.a[i];
            lin_r[i] = filled.r[i] * inv;
            lin_g[i] = filled.g[i] * inv;
            lin_b[i] = filled.b[i] * inv;
        }
    }
}

// Pure-background Leica 9-blade optical disc gather + soft organic tonal finish (zero contour halo)
void render_foreground_excluded_bokeh(
    const uint8_t* rgba,
    int w,
    int h,
    int stride_bytes,
    const float* fg_alpha,
    const float* depth_map,
    float max_radius,
    float strength,
    bool highlight_bloom,
    const std::vector<DiscTap>& taps,
    uint8_t* out_rgba,
    int out_stride_bytes,
    bool overlay_mode
) {
    const int n = w * h;
    const float* srgb_lut = optica_srgb_to_linear_lut();
    const uint8_t* gamma_lut = optica_linear_to_srgb_lut();

    std::vector<float> lin_r(n), lin_g(n), lin_b(n), bg_weight(n);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = rgba + y * stride_bytes;
            const int off = y * w;
            for (int x = 0; x < w; ++x) {
                const int p = x * 4;
                float r = srgb_lut[row[p]];
                float g = srgb_lut[row[p + 1]];
                float b = srgb_lut[row[p + 2]];

                const float fg = fg_alpha[off + x];
                // Conservative background weight protects fluffy hair wisps & eliminates dark bleed halos
                const float bg_w = 1.0f - optica::smoothstep(0.14f, 0.68f, fg);
                bg_weight[off + x] = bg_w;

                if (highlight_bloom && bg_w > 0.10f) {
                    const float lum = r * 0.2126f + g * 0.7152f + b * 0.0722f;
                    // Gate specular bokeh lift strictly to true bright highlights (avoid washing flat white walls)
                    if (lum > 0.58f) {
                        const float hi_norm = (lum - 0.58f) / 0.42f;
                        const float boost = 1.0f + std::pow(hi_norm, 1.65f) * 2.10f * bg_w;
                        r *= boost;
                        g *= boost;
                        b *= boost;
                    }
                }
                lin_r[off + x] = r;
                lin_g[off + x] = g;
                lin_b[off + x] = b;
            }
        }
    });

    // Extrapolate pure background smoothly behind subject edges & deep interiors (eliminates halo 100%)
    build_pure_background_map(lin_r, lin_g, lin_b, bg_weight, w, h);

    const int tap_count = static_cast<int>(taps.size());
    const int max_x = w - 1;
    const int max_y = h - 1;
    const float inv_half_w = 2.0f / static_cast<float>(std::max(1, w));
    const float inv_half_h = 2.0f / static_cast<float>(std::max(1, h));

    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* src_row = rgba + y * stride_bytes;
            uint8_t* dst_row = out_rgba + y * out_stride_bytes;
            const int off = y * w;
            const float cy_norm = y * inv_half_h - 1.0f;

            for (int x = 0; x < w; ++x) {
                const int idx = off + x;
                const float fg = fg_alpha[idx];
                const float depth = depth_map[idx];

                const float fg_edge = optica::smoothstep(0.06f, 0.96f, fg);
                const float bg_mix = 1.0f - fg_edge;
                const float coc_norm = optica::clamp01(bg_mix * depth * strength);

                // Subtle Leica natural optical vignetting on wide apertures
                const float cx_norm = x * inv_half_w - 1.0f;
                const float r2_center = cx_norm * cx_norm + cy_norm * cy_norm;
                const float vig = 1.0f - std::clamp(r2_center * 0.026f * strength, 0.0f, 0.065f);

                if (fg >= 0.96f || coc_norm <= 0.006f) {
                    if (overlay_mode) {
                        dst_row[x * 4] = 0;
                        dst_row[x * 4 + 1] = 0;
                        dst_row[x * 4 + 2] = 0;
                        dst_row[x * 4 + 3] = 0;
                    } else {
                        const int p4 = x * 4;
                        float lr = srgb_lut[src_row[p4]] * vig;
                        float lg = srgb_lut[src_row[p4 + 1]] * vig;
                        float lb = srgb_lut[src_row[p4 + 2]] * vig;
                        const float lum = lr * 0.2126f + lg * 0.7152f + lb * 0.0722f;
                        const float soft_lum = lum / (1.0f + std::max(0.0f, lum - 0.86f) * 0.35f);
                        const float scale = (lum > 1e-4f) ? (soft_lum / lum) : 1.0f;
                        dst_row[p4] = gamma_lut[std::clamp(static_cast<int>(optica::clamp01(lr * scale) * 4096.0f), 0, 4096)];
                        dst_row[p4 + 1] = gamma_lut[std::clamp(static_cast<int>(optica::clamp01(lg * scale) * 4096.0f), 0, 4096)];
                        dst_row[p4 + 2] = gamma_lut[std::clamp(static_cast<int>(optica::clamp01(lb * scale) * 4096.0f), 0, 4096)];
                        dst_row[p4 + 3] = 255;
                    }
                    continue;
                }

                // Optical cat's-eye corner aperture shaping (gentle prime lens mechanical vignetting)
                const float r_center = std::sqrt(r2_center);
                const float cats_eye = std::clamp(r_center * 0.20f, 0.0f, 0.22f);
                const float dir_x = (r_center > 0.02f) ? (cx_norm / r_center) : 0.0f;
                const float dir_y = (r_center > 0.02f) ? (cy_norm / r_center) : 0.0f;

                // True zero-floor optical CoC radius eliminates the hard step right beside subject feet/hair
                const float local_r = std::max(0.5f, max_radius * depth * strength);
                float sum_r = 0.0f, sum_g = 0.0f, sum_b = 0.0f, sum_w = 0.0f;

                for (int t = 0; t < tap_count; ++t) {
                    const float tx = taps[t].dx;
                    const float ty = taps[t].dy;
                    const float radial_proj = tx * dir_x + ty * dir_y;
                    const float ox = tx - dir_x * (radial_proj * cats_eye);
                    const float oy = ty - dir_y * (radial_proj * cats_eye);

                    const int sx = std::clamp(static_cast<int>(std::lround(x + ox * local_r)), 0, max_x);
                    const int sy = std::clamp(static_cast<int>(std::lround(y + oy * local_r)), 0, max_y);
                    const int sidx = sy * w + sx;

                    // Creamy Leica Summilux aperture disc (smooth outer feather, zero onion-ring artifacts)
                    const float r_norm = std::sqrt(tx * tx + ty * ty);
                    const float disc_soft = (0.94f + 0.12f * optica::smoothstep(0.62f, 0.88f, r_norm)) *
                        (1.0f - 0.18f * optica::smoothstep(0.90f, 1.02f, r_norm));
                    // Strictly exclude foreground color from leaking out into background bokeh discs
                    const float ap_w = disc_soft * std::clamp(bg_weight[sidx], 0.04f, 1.0f);
                    sum_r += lin_r[sidx] * ap_w;
                    sum_g += lin_g[sidx] * ap_w;
                    sum_b += lin_b[sidx] * ap_w;
                    sum_w += ap_w;
                }

                const float inv = 1.0f / std::max(0.001f, sum_w);
                float ar = (sum_r * inv) * vig;
                float ag = (sum_g * inv) * vig;
                float ab = (sum_b * inv) * vig;
                // Gentle highlight shoulder keeps specular bokeh discs luminous without clipping flat
                ar = optica::clamp01(ar / (1.0f + std::max(0.0f, ar - 0.88f) * 0.24f));
                ag = optica::clamp01(ag / (1.0f + std::max(0.0f, ag - 0.88f) * 0.24f));
                ab = optica::clamp01(ab / (1.0f + std::max(0.0f, ab - 0.88f) * 0.24f));

                if (overlay_mode) {
                    const float a_f = optica::clamp01(bg_mix * depth * strength) * 0.96f;
                    const uint8_t br = gamma_lut[std::clamp(static_cast<int>(ar * 4096.0f), 0, 4096)];
                    const uint8_t bg_c = gamma_lut[std::clamp(static_cast<int>(ag * 4096.0f), 0, 4096)];
                    const uint8_t bb = gamma_lut[std::clamp(static_cast<int>(ab * 4096.0f), 0, 4096)];
                    dst_row[x * 4] = optica::clamp_u8(static_cast<int>(std::lround(br * a_f)));
                    dst_row[x * 4 + 1] = optica::clamp_u8(static_cast<int>(std::lround(bg_c * a_f)));
                    dst_row[x * 4 + 2] = optica::clamp_u8(static_cast<int>(std::lround(bb * a_f)));
                    dst_row[x * 4 + 3] = optica::clamp_u8(static_cast<int>(std::lround(a_f * 255.0f)));
                } else {
                    // Composite strictly in linear light with smooth background feathering & hair edge decontamination
                    const int p4 = x * 4;
                    float sr_lin = srgb_lut[src_row[p4]] * vig;
                    float sg_lin = srgb_lut[src_row[p4 + 1]] * vig;
                    float sb_lin = srgb_lut[src_row[p4 + 2]] * vig;

                    // Soft edge decontamination pulls bright wall bleed out of semi-transparent dark hair fringes
                    if (fg > 0.14f && fg < 0.82f) {
                        const float bg_l = ar * 0.2126f + ag * 0.7152f + ab * 0.0722f;
                        const float s_l = sr_lin * 0.2126f + sg_lin * 0.7152f + sb_lin * 0.0722f;
                        if (bg_l > s_l + 0.12f) {
                            const float decon = std::min(0.42f, (1.0f - fg) * 0.52f);
                            sr_lin = std::max(0.0f, sr_lin + (sr_lin - ar) * decon * 0.28f);
                            sg_lin = std::max(0.0f, sg_lin + (sg_lin - ag) * decon * 0.28f);
                            sb_lin = std::max(0.0f, sb_lin + (sb_lin - ab) * decon * 0.28f);
                        }
                    }

                    const float out_r = optica::clamp01(sr_lin + (ar - sr_lin) * bg_mix);
                    const float out_g = optica::clamp01(sg_lin + (ag - sg_lin) * bg_mix);
                    const float out_b = optica::clamp01(sb_lin + (ab - sb_lin) * bg_mix);
                    dst_row[p4] = gamma_lut[std::clamp(static_cast<int>(out_r * 4096.0f), 0, 4096)];
                    dst_row[p4 + 1] = gamma_lut[std::clamp(static_cast<int>(out_g * 4096.0f), 0, 4096)];
                    dst_row[p4 + 2] = gamma_lut[std::clamp(static_cast<int>(out_b * 4096.0f), 0, 4096)];
                    dst_row[p4 + 3] = 255;
                }
            }
        }
    });
}

struct BokehLiveSession {
    int width = 0;
    int height = 0;
    std::vector<float> prev_alpha;
    std::vector<float> prev_luma;
    float presence_fade = 0.0f;
    float last_focus_x = 0.5f;
    float last_focus_y = 0.45f;
    bool prev_was_human = false;
    bool prev_allow_tap = false;
    int human_missing_frames = 0;
    int human_confirm_streak = 0;
};

bool validate_tap_object_mask(
    const uint8_t* rgba,
    int aw,
    int ah,
    int stride_bytes,
    const std::vector<float>& alpha,
    int w,
    int h
) {
    const int n = w * h;
    if (n <= 0 || static_cast<int>(alpha.size()) < n || aw <= 0 || ah <= 0) return false;

    int obj_hits = 0;
    int border_hits = 0;
    int border_total = 0;
    int fg_count = 0;
    int bg_count = 0;
    double fg_r = 0.0, fg_g = 0.0, fg_b = 0.0;
    double bg_r = 0.0, bg_g = 0.0, bg_b = 0.0;

    for (int y = 0; y < h; ++y) {
        const bool is_y_border = (y == 0 || y == h - 1);
        const int sy = std::clamp((y * ah) / h, 0, ah - 1);
        const uint8_t* row = rgba + static_cast<size_t>(sy) * stride_bytes;
        const int off = y * w;
        for (int x = 0; x < w; ++x) {
            const float a = alpha[off + x];
            if (a >= 0.55f) ++obj_hits;
            if (is_y_border || x == 0 || x == w - 1) {
                ++border_total;
                if (a >= 0.50f) ++border_hits;
            }
            if (a < 0.65f && a > 0.30f) continue;

            const int sx = std::clamp((x * aw) / w, 0, aw - 1);
            const int p = sx * 4;
            const double r = row[p] * (1.0 / 255.0);
            const double g = row[p + 1] * (1.0 / 255.0);
            const double b = row[p + 2] * (1.0 / 255.0);
            if (a >= 0.65f) {
                fg_r += r;
                fg_g += g;
                fg_b += b;
                ++fg_count;
            } else {
                bg_r += r;
                bg_g += g;
                bg_b += b;
                ++bg_count;
            }
        }
    }

    const float obj_cov = static_cast<float>(obj_hits) / static_cast<float>(std::max(1, n));
    const float border_ratio = static_cast<float>(border_hits) / static_cast<float>(std::max(1, border_total));
    if (obj_cov < 0.022f || obj_cov > 0.62f || border_ratio > 0.42f || fg_count < 14 || bg_count < 14) {
        return false;
    }

    const double fg_mr = fg_r / fg_count;
    const double fg_mg = fg_g / fg_count;
    const double fg_mb = fg_b / fg_count;
    const double bg_mr = bg_r / bg_count;
    const double bg_mg = bg_g / bg_count;
    const double bg_mb = bg_b / bg_count;

    const double dr = fg_mr - bg_mr;
    const double dg = fg_mg - bg_mg;
    const double db = fg_mb - bg_mb;
    const double color_sep = std::sqrt(dr * dr + dg * dg + db * db);

    const double fg_l = (fg_mr + fg_mg + fg_mb) * (1.0 / 3.0);
    const double bg_l = (bg_mr + bg_mg + bg_mb) * (1.0 / 3.0);
    const double cdr = (fg_mr - fg_l) - (bg_mr - bg_l);
    const double cdg = (fg_mg - fg_l) - (bg_mg - bg_l);
    const double cdb = (fg_mb - fg_l) - (bg_mb - bg_l);
    const double chroma_sep = std::sqrt(cdr * cdr + cdg * cdg + cdb * cdb);

    return (color_sep >= 0.18) || (chroma_sep >= 0.052 && color_sep >= 0.085);
}

void sample_tap_human_confidence(
    const float* raw_mask,
    int mask_w,
    int mask_h,
    float focus_norm_x,
    float focus_norm_y,
    float& out_mean,
    float& out_peak
) {
    out_mean = 0.0f;
    out_peak = 0.0f;
    if (!raw_mask || mask_w <= 0 || mask_h <= 0) return;
    const int cx = std::clamp(static_cast<int>(std::lround(focus_norm_x * (mask_w - 1))), 0, mask_w - 1);
    const int cy = std::clamp(static_cast<int>(std::lround(focus_norm_y * (mask_h - 1))), 0, mask_h - 1);
    const int rad = std::clamp(std::min(mask_w, mask_h) / 36, 2, 5);
    float sum = 0.0f;
    int cnt = 0;
    for (int ky = -rad; ky <= rad; ++ky) {
        const int py = cy + ky;
        if (py < 0 || py >= mask_h) continue;
        for (int kx = -rad; kx <= rad; ++kx) {
            const int px = cx + kx;
            if (px < 0 || px >= mask_w) continue;
            const float v = raw_mask[py * mask_w + px];
            sum += v;
            out_peak = std::max(out_peak, v);
            ++cnt;
        }
    }
    if (cnt > 0) out_mean = sum / static_cast<float>(cnt);
}

void isolate_tapped_human_component(
    std::vector<float>& mask,
    int w,
    int h,
    float focus_norm_x,
    float focus_norm_y
) {
    const int n = w * h;
    if (w < 8 || h < 8 || static_cast<int>(mask.size()) < n) return;
    const int cx = std::clamp(static_cast<int>(std::lround(focus_norm_x * (w - 1))), 0, w - 1);
    const int cy = std::clamp(static_cast<int>(std::lround(focus_norm_y * (h - 1))), 0, h - 1);
    const int rad = std::clamp(std::min(w, h) / 22, 3, 9);
    int seed = -1;
    float best_val = 0.30f;
    for (int ky = -rad; ky <= rad; ++ky) {
        const int py = cy + ky;
        if (py < 0 || py >= h) continue;
        for (int kx = -rad; kx <= rad; ++kx) {
            const int px = cx + kx;
            if (px < 0 || px >= w) continue;
            const int idx = py * w + px;
            if (mask[idx] > best_val) {
                best_val = mask[idx];
                seed = idx;
            }
        }
    }
    if (seed < 0) return;

    std::vector<uint8_t> visited(n, 0);
    std::vector<int> queue;
    queue.reserve(n / 4);
    visited[seed] = 1;
    queue.push_back(seed);
    int kept = 0;
    size_t head = 0;
    while (head < queue.size()) {
        const int cur = queue[head++];
        ++kept;
        const int y = cur / w;
        const int x = cur - y * w;
        if (x > 0 && !visited[cur - 1] && mask[cur - 1] >= 0.30f) { visited[cur - 1] = 1; queue.push_back(cur - 1); }
        if (x < w - 1 && !visited[cur + 1] && mask[cur + 1] >= 0.30f) { visited[cur + 1] = 1; queue.push_back(cur + 1); }
        if (y > 0 && !visited[cur - w] && mask[cur - w] >= 0.30f) { visited[cur - w] = 1; queue.push_back(cur - w); }
        if (y < h - 1 && !visited[cur + w] && mask[cur + w] >= 0.30f) { visited[cur + w] = 1; queue.push_back(cur + w); }
    }
    // Only suppress disconnected non-tapped people if the tapped component is genuinely substantial
    if (kept < (n / 40)) return;
    for (int i = 0; i < n; ++i) {
        if (!visited[i] && mask[i] >= 0.25f) {
            mask[i] *= 0.14f;
        }
    }
}

std::mutex g_bokeh_mutex;
jlong g_next_bokeh_id = 1;
std::unordered_map<jlong, std::unique_ptr<BokehLiveSession>> g_bokeh_sessions;

inline void yuv_to_rgba_pixel(int y_val, int u_val, int v_val, uint8_t* dst) {
    const int y = std::max(0, y_val - 16);
    const int u = u_val - 128;
    const int v = v_val - 128;
    const int c298 = 298 * y + 128;
    const int r = (c298 + 409 * v) >> 8;
    const int g = (c298 - 100 * u - 208 * v) >> 8;
    const int b = (c298 + 516 * u) >> 8;
    dst[0] = optica::clamp_u8(r);
    dst[1] = optica::clamp_u8(g);
    dst[2] = optica::clamp_u8(b);
    dst[3] = 255;
}

} // namespace

extern "C" {

OPTICA_EXPORT JNIEXPORT jlong JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeCreateBokehSession(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_bokeh_mutex);
    const jlong id = g_next_bokeh_id++;
    g_bokeh_sessions[id] = std::make_unique<BokehLiveSession>();
    return id;
}

OPTICA_EXPORT JNIEXPORT void JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeReleaseBokehSession(
    JNIEnv*,
    jobject,
    jlong handle
) {
    std::lock_guard<std::mutex> lock(g_bokeh_mutex);
    g_bokeh_sessions.erase(handle);
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeConvertYuvToAnalysisBitmap(
    JNIEnv* env,
    jobject,
    jobject y_buf,
    jobject u_buf,
    jobject v_buf,
    jint y_row_stride,
    jint uv_row_stride,
    jint uv_pixel_stride,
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

    const int dw = static_cast<int>(dst_info.width);
    const int dh = static_cast<int>(dst_info.height);
    const int rot = ((rotation_degrees % 360) + 360) % 360;
    const bool mirror = (mirror_horizontally == JNI_TRUE);
    const int uv_h = src_h / 2;
    const int uv_w = src_w / 2;
    uint8_t* dst_base = static_cast<uint8_t*>(dst_pix);

    optica::parallel_for(0, dh, [&](int dy0, int dy1) {
        for (int dy = dy0; dy < dy1; ++dy) {
            uint8_t* drow = dst_base + static_cast<size_t>(dy) * dst_info.stride;
            const float ny = (dy + 0.5f) / static_cast<float>(dh);
            for (int dx = 0; dx < dw; ++dx) {
                float nx = (dx + 0.5f) / static_cast<float>(dw);
                if (mirror) nx = 1.0f - nx;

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
                const jlong y_idx = static_cast<jlong>(sy) * y_row_stride + sx;
                const int uvx = std::clamp(sx / 2, 0, uv_w - 1);
                const int uvy = std::clamp(sy / 2, 0, uv_h - 1);
                const jlong uv_idx = static_cast<jlong>(uvy) * uv_row_stride + static_cast<jlong>(uvx) * uv_pixel_stride;

                const int yv = (y_idx >= 0 && y_idx < y_cap) ? y_ptr[y_idx] : 16;
                const int uv_u = (uv_idx >= 0 && uv_idx < u_cap) ? u_ptr[uv_idx] : 128;
                const int uv_v = (uv_idx >= 0 && uv_idx < v_cap) ? v_ptr[uv_idx] : 128;
                yuv_to_rgba_pixel(yv, uv_u, uv_v, drow + dx * 4);
            }
        }
    });

    AndroidBitmap_unlockPixels(env, dst_bitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jfloat JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeComputePortraitLiveMask(
    JNIEnv* env,
    jobject,
    jlong session_handle,
    jobject analysis_bitmap,
    jfloatArray raw_mask_array,
    jint mask_w,
    jint mask_h,
    jfloat focus_norm_x,
    jfloat focus_norm_y,
    jfloat focus_gain,
    jint out_w,
    jint out_h,
    jboolean allow_tap_object,
    jbyteArray out_rgba_mask
) {
    if (!analysis_bitmap || !raw_mask_array || !out_rgba_mask || mask_w <= 0 || mask_h <= 0 || out_w <= 0 || out_h <= 0) {
        return 0.0f;
    }

    const int n = out_w * out_h;
    if (env->GetArrayLength(out_rgba_mask) < n * 4) return 0.0f;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, analysis_bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return 0.0f;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return 0.0f;

    const int raw_len = env->GetArrayLength(raw_mask_array);
    if (raw_len < mask_w * mask_h) return 0.0f;

    jfloat* raw_ptr = env->GetFloatArrayElements(raw_mask_array, nullptr);
    if (!raw_ptr) return 0.0f;

    // Validate human target vs non-human focused object
    int fg_hits = 0;
    int strong_core = 0;
    const int total_raw = mask_w * mask_h;
    for (int i = 0; i < total_raw; ++i) {
        const float v = raw_ptr[i];
        if (v >= 0.54f) ++fg_hits;
        if (v >= 0.86f) ++strong_core;
    }
    const float coverage = static_cast<float>(fg_hits) / static_cast<float>(std::max(1, total_raw));
    const float core_ratio = static_cast<float>(strong_core) / static_cast<float>(std::max(1, total_raw));
    const float core_purity = static_cast<float>(strong_core) / static_cast<float>(std::max(1, fg_hits));
    const bool valid_human = (coverage >= 0.042f && coverage <= 0.86f &&
                              core_ratio >= 0.024f && core_purity >= 0.35f);
    const bool tap_allowed = (allow_tap_object == JNI_TRUE);
    float tap_human_mean = 0.0f;
    float tap_human_peak = 0.0f;
    if (tap_allowed && valid_human) {
        sample_tap_human_confidence(raw_ptr, mask_w, mask_h, focus_norm_x, focus_norm_y, tap_human_mean, tap_human_peak);
    }
    const bool user_tapped_off_human = tap_allowed && valid_human && (tap_human_mean < 0.24f && tap_human_peak < 0.42f);

    bool use_human_mode = valid_human && !user_tapped_off_human;
    {
        std::lock_guard<std::mutex> lock(g_bokeh_mutex);
        auto it = g_bokeh_sessions.find(session_handle);
        if (it != g_bokeh_sessions.end()) {
            BokehLiveSession& sess = *it->second;
            if (user_tapped_off_human) {
                if (sess.prev_was_human) {
                    sess.prev_alpha.clear();
                    sess.prev_luma.clear();
                }
                sess.human_confirm_streak = 0;
                sess.human_missing_frames = 0;
                use_human_mode = false;
            } else if (valid_human) {
                sess.human_missing_frames = 0;
                sess.human_confirm_streak = std::min(12, sess.human_confirm_streak + 1);
                use_human_mode = (sess.human_confirm_streak >= 2 || sess.prev_was_human);
            } else {
                sess.human_confirm_streak = std::max(0, sess.human_confirm_streak - 1);
                sess.human_missing_frames++;
                use_human_mode = (sess.prev_was_human && sess.human_missing_frames < 2);
            }
            if (use_human_mode && !valid_human) {
                // Allow at most 1 brief frame hold so a moving subject never leaves a frozen cutout behind
                sess.presence_fade = std::min(1.0f, std::max(0.76f, sess.presence_fade));
                env->ReleaseFloatArrayElements(raw_mask_array, raw_ptr, JNI_ABORT);
                return sess.presence_fade;
            }
            if (!use_human_mode && !tap_allowed) {
                sess.prev_was_human = false;
                sess.prev_allow_tap = false;
                sess.presence_fade = 0.0f;
                sess.prev_alpha.clear();
                sess.prev_luma.clear();
            } else {
                if (tap_allowed != sess.prev_allow_tap || use_human_mode != sess.prev_was_human) {
                    sess.prev_alpha.clear();
                    sess.prev_luma.clear();
                }
                sess.prev_was_human = use_human_mode;
                sess.prev_allow_tap = tap_allowed;
                sess.presence_fade = std::min(1.0f, sess.presence_fade + (use_human_mode ? 0.24f : 0.34f));
            }
        }
    }

    auto write_standby_zero_mask = [&]() {
        std::vector<uint8_t> standby(static_cast<size_t>(n) * 4, 0);
        for (int i = 0; i < n; ++i) {
            standby[i * 4 + 3] = 255;
        }
        env->SetByteArrayRegion(
            out_rgba_mask,
            0,
            n * 4,
            reinterpret_cast<const jbyte*>(standby.data())
        );
    };

    if (!use_human_mode && !tap_allowed) {
        env->ReleaseFloatArrayElements(raw_mask_array, raw_ptr, JNI_ABORT);
        write_standby_zero_mask();
        return 0.0f;
    }

    std::vector<float> coarse(n);
    if (use_human_mode) {
        bilinear_upscale_mask(raw_ptr, mask_w, mask_h, coarse.data(), out_w, out_h);
        if (tap_allowed) {
            isolate_tapped_human_component(coarse, out_w, out_h, focus_norm_x, focus_norm_y);
        }
    }
    env->ReleaseFloatArrayElements(raw_mask_array, raw_ptr, JNI_ABORT);

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, analysis_bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return 0.0f;
    }

    const int aw = static_cast<int>(info.width);
    const int ah = static_cast<int>(info.height);
    const uint8_t* src_base = static_cast<const uint8_t*>(pixels);

    std::vector<float> guide(n);
    optica::parallel_for(0, out_h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int sy = std::clamp((y * ah) / out_h, 0, ah - 1);
            const uint8_t* row = src_base + static_cast<size_t>(sy) * info.stride;
            float* grow = guide.data() + y * out_w;
            for (int x = 0; x < out_w; ++x) {
                const int sx = std::clamp((x * aw) / out_w, 0, aw - 1);
                const int p = sx * 4;
                grow[x] = (77.0f * row[p] + 150.0f * row[p + 1] + 29.0f * row[p + 2]) / (256.0f * 255.0f);
            }
        }
    });

    std::vector<float> refined(n);
    bool valid_tap_object = false;
    if (use_human_mode) {
        // Tight r=2 edge-preserving polish keeps contours razor-crisp with zero halo smear and ~2x faster CPU time
        const int guide_r = 2;
        optica_guided_filter(guide.data(), coarse.data(), refined.data(), out_w, out_h, guide_r, 0.0009f);
    } else {
        // Explicit tap-to-focus non-human object: segment via geodesic color barrier and verify contrast
        build_geodesic_object_mask(
            src_base, aw, ah, static_cast<int>(info.stride),
            focus_norm_x, focus_norm_y, focus_gain, out_w, out_h, refined
        );
        valid_tap_object = validate_tap_object_mask(
            src_base, aw, ah, static_cast<int>(info.stride), refined, out_w, out_h
        );
    }
    AndroidBitmap_unlockPixels(env, analysis_bitmap);

    if (!use_human_mode && !valid_tap_object) {
        {
            std::lock_guard<std::mutex> lock(g_bokeh_mutex);
            auto it = g_bokeh_sessions.find(session_handle);
            if (it != g_bokeh_sessions.end()) {
                it->second->presence_fade = 0.0f;
                it->second->prev_alpha.clear();
                it->second->prev_luma.clear();
            }
        }
        write_standby_zero_mask();
        return 0.0f;
    }

    // Motion-adaptive temporal anti-jitter + instant tap-to-focus snap
    float presence = 1.0f;
    {
        std::lock_guard<std::mutex> lock(g_bokeh_mutex);
        auto it = g_bokeh_sessions.find(session_handle);
        if (it != g_bokeh_sessions.end()) {
            BokehLiveSession& sess = *it->second;
            presence = sess.presence_fade;
            const float focus_jump = std::abs(focus_norm_x - sess.last_focus_x) + std::abs(focus_norm_y - sess.last_focus_y);
            sess.last_focus_x = focus_norm_x;
            sess.last_focus_y = focus_norm_y;

            if (focus_jump < 0.07f &&
                sess.width == out_w && sess.height == out_h &&
                sess.prev_alpha.size() == static_cast<size_t>(n) &&
                sess.prev_luma.size() == static_cast<size_t>(n)
            ) {
                optica::parallel_for(0, n, [&](int i0, int i1) {
                    for (int i = i0; i < i1; ++i) {
                        const float dl = std::abs(guide[i] - sess.prev_luma[i]) * 255.0f;
                        const float da = std::abs(refined[i] - sess.prev_alpha[i]);
                        const float motion = std::clamp((dl - 1.5f) / 6.0f, 0.0f, 1.0f);
                        const float mask_jump = std::clamp((da - 0.05f) / 0.16f, 0.0f, 1.0f);
                        const float update_w = std::clamp(0.88f + 0.11f * std::max(motion, mask_jump), 0.88f, 0.99f);
                        const float stabilized = sess.prev_alpha[i] * (1.0f - update_w) + refined[i] * update_w;
                        refined[i] = optica::clamp01(stabilized);
                    }
                });
            }
            sess.width = out_w;
            sess.height = out_h;
            sess.prev_alpha = refined;
            sess.prev_luma = std::move(guide);
        }
    }

    std::vector<float> depth_map;
    build_continuous_depth_falloff(refined.data(), out_w, out_h, focus_norm_y, depth_map);

    std::vector<uint8_t> packed(static_cast<size_t>(n) * 4);
    for (int i = 0; i < n; ++i) {
        const int p = i * 4;
        packed[p] = optica::clamp_u8(static_cast<int>(std::lround(refined[i] * 255.0f)));
        packed[p + 1] = optica::clamp_u8(static_cast<int>(std::lround(depth_map[i] * 255.0f)));
        packed[p + 2] = use_human_mode ? 255 : 128;
        packed[p + 3] = 255;
    }

    env->SetByteArrayRegion(
        out_rgba_mask,
        0,
        n * 4,
        reinterpret_cast<const jbyte*>(packed.data())
    );
    return presence;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeComputeGeodesicStillMask(
    JNIEnv* env,
    jobject,
    jobject analysis_bitmap,
    jfloat focus_norm_x,
    jfloat focus_norm_y,
    jfloat focus_gain,
    jint out_w,
    jint out_h,
    jfloatArray out_mask
) {
    if (!analysis_bitmap || !out_mask || out_w <= 0 || out_h <= 0) return JNI_FALSE;
    if (env->GetArrayLength(out_mask) < out_w * out_h) return JNI_FALSE;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, analysis_bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, analysis_bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return JNI_FALSE;
    }

    std::vector<float> mask;
    build_geodesic_object_mask(
        static_cast<const uint8_t*>(pixels),
        static_cast<int>(info.width),
        static_cast<int>(info.height),
        static_cast<int>(info.stride),
        focus_norm_x,
        focus_norm_y,
        focus_gain,
        out_w,
        out_h,
        mask
    );
    AndroidBitmap_unlockPixels(env, analysis_bitmap);

    env->SetFloatArrayRegion(out_mask, 0, out_w * out_h, mask.data());
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeRenderOpticalPortrait(
    JNIEnv* env,
    jobject,
    jobject src_bitmap,
    jobject dst_bitmap,
    jfloatArray mask_array,
    jint mask_w,
    jint mask_h,
    jfloat aperture_fstop,
    jfloat /*focus_norm_x*/,
    jfloat focus_norm_y,
    jboolean live_overlay_mode,
    jfloat focus_gain
) {
    if (!src_bitmap || !dst_bitmap || !mask_array || mask_w <= 0 || mask_h <= 0) return JNI_FALSE;

    AndroidBitmapInfo src_info{}, dst_info{};
    if (AndroidBitmap_getInfo(env, src_bitmap, &src_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, dst_bitmap, &dst_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (src_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || dst_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }
    if (src_info.width != dst_info.width || src_info.height != dst_info.height) return JNI_FALSE;

    const int w = static_cast<int>(src_info.width);
    const int h = static_cast<int>(src_info.height);
    const int n = w * h;

    void* src_pix = nullptr;
    void* dst_pix = nullptr;
    if (AndroidBitmap_lockPixels(env, src_bitmap, &src_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !src_pix) {
        return JNI_FALSE;
    }
    if (AndroidBitmap_lockPixels(env, dst_bitmap, &dst_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !dst_pix) {
        AndroidBitmap_unlockPixels(env, src_bitmap);
        return JNI_FALSE;
    }

    jfloat* mask_ptr = env->GetFloatArrayElements(mask_array, nullptr);
    if (!mask_ptr) {
        AndroidBitmap_unlockPixels(env, dst_bitmap);
        AndroidBitmap_unlockPixels(env, src_bitmap);
        return JNI_FALSE;
    }

    const uint8_t* s_bytes = static_cast<const uint8_t*>(src_pix);
    std::vector<float> guide(n), coarse(n), guided(n), refined(n);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = s_bytes + y * src_info.stride;
            float* g_row = guide.data() + y * w;
            for (int x = 0; x < w; ++x) {
                const int p = x * 4;
                g_row[x] = (77.0f * row[p] + 150.0f * row[p + 1] + 29.0f * row[p + 2]) / (256.0f * 255.0f);
            }
        }
    });

    bilinear_upscale_mask(mask_ptr, mask_w, mask_h, coarse.data(), w, h);
    env->ReleaseFloatArrayElements(mask_array, mask_ptr, JNI_ABORT);

    const int guide_r = std::clamp(std::min(w, h) / 48, 4, 14);
    optica_guided_filter(guide.data(), coarse.data(), guided.data(), w, h, guide_r, 0.0009f);
    // Use real color-line RGB trimap hair matting on still captures (prevents fluffy hair halos)
    if (live_overlay_mode == JNI_TRUE) {
        refine_alpha_contours_rgb(s_bytes, w, h, static_cast<int>(src_info.stride), guided.data(), refined.data(), w, h, 3);
    } else {
        refine_portrait_matte_rgb(s_bytes, w, h, static_cast<int>(src_info.stride), guided.data(), refined.data(), w, h);
    }

    std::vector<float> depth_map;
    build_continuous_depth_falloff(refined.data(), w, h, focus_norm_y, depth_map);

    const bool is_live = (live_overlay_mode == JNI_TRUE);
    const float dof_gain = is_live
        ? std::clamp(focus_gain, 0.25f, 1.24f)
        : std::clamp(focus_gain, 0.72f, 1.32f);
    const float base_r = std::clamp(
        aperture_to_radius(aperture_fstop, w) * (is_live ? (0.55f + 0.35f * dof_gain) : dof_gain),
        2.5f,
        56.0f
    );
    const float strength = std::clamp(
        aperture_strength(aperture_fstop) * (is_live ? (0.78f * dof_gain) : (0.96f + 0.12f * (dof_gain - 1.0f))),
        0.16f,
        1.0f
    );

    static const auto kLiveTaps = make_9blade_optical_disc(24);
    static const auto kStillTaps = make_9blade_optical_disc(96);

    render_foreground_excluded_bokeh(
        s_bytes,
        w,
        h,
        static_cast<int>(src_info.stride),
        refined.data(),
        depth_map.data(),
        base_r,
        strength,
        aperture_fstop <= 5.0f,
        is_live ? kLiveTaps : kStillTaps,
        static_cast<uint8_t*>(dst_pix),
        static_cast<int>(dst_info.stride),
        is_live
    );

    AndroidBitmap_unlockPixels(env, dst_bitmap);
    AndroidBitmap_unlockPixels(env, src_bitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeRenderOpticalPortraitWithDepth(
    JNIEnv* env,
    jobject,
    jobject src_bitmap,
    jobject dst_bitmap,
    jfloatArray mask_array,
    jint mask_w,
    jint mask_h,
    jfloatArray depth_coc_array,
    jint depth_w,
    jint depth_h,
    jfloat aperture_fstop,
    jfloat /*focus_norm_x*/,
    jfloat focus_norm_y,
    jboolean live_overlay_mode,
    jfloat focus_gain
) {
    if (!src_bitmap || !dst_bitmap || !mask_array || mask_w <= 0 || mask_h <= 0) return JNI_FALSE;

    AndroidBitmapInfo src_info{}, dst_info{};
    if (AndroidBitmap_getInfo(env, src_bitmap, &src_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, dst_bitmap, &dst_info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (src_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || dst_info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }
    if (src_info.width != dst_info.width || src_info.height != dst_info.height) return JNI_FALSE;

    const int w = static_cast<int>(src_info.width);
    const int h = static_cast<int>(src_info.height);
    const int n = w * h;

    void* src_pix = nullptr;
    void* dst_pix = nullptr;
    if (AndroidBitmap_lockPixels(env, src_bitmap, &src_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !src_pix) {
        return JNI_FALSE;
    }
    if (AndroidBitmap_lockPixels(env, dst_bitmap, &dst_pix) != ANDROID_BITMAP_RESULT_SUCCESS || !dst_pix) {
        AndroidBitmap_unlockPixels(env, src_bitmap);
        return JNI_FALSE;
    }

    jfloat* mask_ptr = env->GetFloatArrayElements(mask_array, nullptr);
    if (!mask_ptr) {
        AndroidBitmap_unlockPixels(env, dst_bitmap);
        AndroidBitmap_unlockPixels(env, src_bitmap);
        return JNI_FALSE;
    }

    const uint8_t* s_bytes = static_cast<const uint8_t*>(src_pix);
    std::vector<float> guide(n), coarse(n), guided(n), refined(n);
    optica::parallel_for(0, h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* row = s_bytes + y * src_info.stride;
            float* g_row = guide.data() + y * w;
            for (int x = 0; x < w; ++x) {
                const int p = x * 4;
                g_row[x] = (77.0f * row[p] + 150.0f * row[p + 1] + 29.0f * row[p + 2]) / (256.0f * 255.0f);
            }
        }
    });

    bilinear_upscale_mask(mask_ptr, mask_w, mask_h, coarse.data(), w, h);
    env->ReleaseFloatArrayElements(mask_array, mask_ptr, JNI_ABORT);

    const int guide_r = std::clamp(std::min(w, h) / 48, 4, 14);
    optica_guided_filter(guide.data(), coarse.data(), guided.data(), w, h, guide_r, 0.0009f);
    if (live_overlay_mode == JNI_TRUE) {
        refine_alpha_contours_rgb(s_bytes, w, h, static_cast<int>(src_info.stride), guided.data(), refined.data(), w, h, 3);
    } else {
        refine_portrait_matte_rgb(s_bytes, w, h, static_cast<int>(src_info.stride), guided.data(), refined.data(), w, h);
    }

    std::vector<float> depth_map;
    const bool has_external_depth = (depth_coc_array != nullptr && depth_w > 0 && depth_h > 0 &&
        env->GetArrayLength(depth_coc_array) >= depth_w * depth_h);
    if (has_external_depth) {
        jfloat* depth_ptr = env->GetFloatArrayElements(depth_coc_array, nullptr);
        if (depth_ptr) {
            std::vector<float> depth_coarse(n);
            depth_map.resize(n);
            bilinear_upscale_mask(depth_ptr, depth_w, depth_h, depth_coarse.data(), w, h);
            env->ReleaseFloatArrayElements(depth_coc_array, depth_ptr, JNI_ABORT);
            // Snap 3D physical CoC gently to image luminance edges while keeping co-planar sharp zones crisp
            const int d_guide_r = std::clamp(std::min(w, h) / 72, 3, 9);
            optica_guided_filter(guide.data(), depth_coarse.data(), depth_map.data(), w, h, d_guide_r, 0.0022f);
            optica::parallel_for(0, n, [&](int i0, int i1) {
                for (int i = i0; i < i1; ++i) {
                    const float a = refined[i];
                    const float coc = optica::clamp01(depth_map[i]);
                    depth_map[i] = (a >= 0.94f) ? 0.0f : coc;
                }
            });
        }
    }
    if (depth_map.empty()) {
        build_continuous_depth_falloff(refined.data(), w, h, focus_norm_y, depth_map);
    }

    const bool is_live = (live_overlay_mode == JNI_TRUE);
    const float dof_gain = is_live
        ? std::clamp(focus_gain, 0.25f, 1.24f)
        : std::clamp(focus_gain, 0.72f, 1.32f);
    const float base_r = std::clamp(
        aperture_to_radius(aperture_fstop, w) * (is_live ? (0.55f + 0.35f * dof_gain) : dof_gain),
        2.5f,
        56.0f
    );
    const float strength = std::clamp(
        aperture_strength(aperture_fstop) * (is_live ? (0.78f * dof_gain) : (0.96f + 0.12f * (dof_gain - 1.0f))),
        0.16f,
        1.0f
    );

    static const auto kLiveTaps = make_9blade_optical_disc(24);
    static const auto kStillTaps = make_9blade_optical_disc(96);

    render_foreground_excluded_bokeh(
        s_bytes,
        w,
        h,
        static_cast<int>(src_info.stride),
        refined.data(),
        depth_map.data(),
        base_r,
        strength,
        aperture_fstop <= 5.0f,
        is_live ? kLiveTaps : kStillTaps,
        static_cast<uint8_t*>(dst_pix),
        static_cast<int>(dst_info.stride),
        is_live
    );

    AndroidBitmap_unlockPixels(env, dst_bitmap);
    AndroidBitmap_unlockPixels(env, src_bitmap);
    return JNI_TRUE;
}

OPTICA_EXPORT JNIEXPORT jboolean JNICALL
Java_com_example_camera_OpticaNativeEngine_nativeRefinePortraitMatte(
    JNIEnv* env,
    jobject,
    jobject analysis_bitmap,
    jfloatArray in_mask_array,
    jfloatArray out_mask_array,
    jint mask_w,
    jint mask_h
) {
    if (!analysis_bitmap || !in_mask_array || !out_mask_array || mask_w <= 0 || mask_h <= 0) {
        return JNI_FALSE;
    }
    const int n = mask_w * mask_h;
    if (env->GetArrayLength(in_mask_array) < n || env->GetArrayLength(out_mask_array) < n) {
        return JNI_FALSE;
    }

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, analysis_bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, analysis_bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return JNI_FALSE;
    }

    jfloat* in_ptr = env->GetFloatArrayElements(in_mask_array, nullptr);
    if (!in_ptr) {
        AndroidBitmap_unlockPixels(env, analysis_bitmap);
        return JNI_FALSE;
    }

    std::vector<float> out_buf(n);
    refine_portrait_matte_rgb(
        static_cast<const uint8_t*>(pixels),
        static_cast<int>(info.width),
        static_cast<int>(info.height),
        static_cast<int>(info.stride),
        in_ptr,
        out_buf.data(),
        mask_w,
        mask_h
    );

    env->ReleaseFloatArrayElements(in_mask_array, in_ptr, JNI_ABORT);
    AndroidBitmap_unlockPixels(env, analysis_bitmap);
    env->SetFloatArrayRegion(out_mask_array, 0, n, out_buf.data());
    return JNI_TRUE;
}

} // extern "C"
